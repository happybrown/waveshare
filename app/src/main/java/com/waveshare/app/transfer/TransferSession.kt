package com.waveshare.app.transfer

import com.waveshare.app.protocol.FrameCodec
import com.waveshare.app.security.EncryptedFrame
import com.waveshare.app.security.LanCrypto
import com.waveshare.app.security.LanSessionCipher
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

data class FileItemMeta(
    val name: String,
    val size: Long,
    val sha256: String,
    val mimeType: String = "application/octet-stream"
) {
    val isDangerous: Boolean get() = FrameCodec.isPotentiallyDangerousFile(name)
}

data class IncomingPairRequest(
    val senderName: String,
    val sasCode: String,
    val files: List<FileItemMeta>,
    val totalBytes: Long,
    /** Peer's IP as seen on the socket; used to rate-limit pair prompts per sender. */
    val senderAddress: String = ""
)

data class TransferProgress(
    val active: Boolean,
    val direction: String, // "SEND" or "RECV"
    val fileName: String,
    val transferredBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val statusText: String
)

/**
 * Full M2 encrypted TCP transfer protocol:
 * HELLO(ECDH P-256 + salt) -> AES-256-GCM directional session -> PAIR_REQ/ACCEPT(6-digit SAS)
 * -> FILE_META (cross-checked against PAIR_REQ) -> FILE_READY(sha256-scoped resume offset)
 * -> FILE_CHUNK stream (capped to declared size) -> SHA-256 verify -> atomic commit -> FILE_ACK
 */
object TransferProtocol {

    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val MAX_FILE_COUNT = 1000
    private const val MAX_FILE_BYTES = 20L * 1024 * 1024 * 1024 // 20 GB safety cap
    internal const val MAX_CHUNK_BYTES = 1024 * 1024 // 1 MB (comfortably below 2 MB frame cap)
    private const val TRANSFER_IO_TIMEOUT_MS = 30_000
    /** Sender's wait for PAIR_ACCEPT/REJECT; PairPromptTiming derives its cap from this. */
    internal const val PAIR_WAIT_TIMEOUT_MS = 75_000L // > 60s receiver prompt timeout
    private val MIME_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9!#\$&^_.+-]{0,63}/[a-zA-Z0-9][a-zA-Z0-9!#\$&^_.+-]{0,63}\$")

    internal fun sanitizeMimeType(raw: String?): String {
        val candidate = raw?.trim().orEmpty()
        return if (MIME_REGEX.matches(candidate)) candidate else "application/octet-stream"
    }

    internal fun encodeB64(bytes: ByteArray): String {
        val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else 0
            sb.append(B64_CHARS[b0 ushr 2])
            sb.append(B64_CHARS[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            sb.append(if (i + 1 < bytes.size) B64_CHARS[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
            sb.append(if (i + 2 < bytes.size) B64_CHARS[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    internal fun decodeB64(s: String): ByteArray {
        val clean = s.filterNot { it == '\n' || it == '\r' || it == ' ' }
        require(clean.length % 4 == 0) { "Invalid Base64 length: ${clean.length}" }
        if (clean.isEmpty()) return ByteArray(0)

        val out = ByteArray((clean.length / 4) * 3)
        var outLen = 0
        var i = 0
        while (i < clean.length) {
            val ch0 = clean[i]
            val ch1 = clean[i + 1]
            val ch2 = clean[i + 2]
            val ch3 = clean[i + 3]

            val c0 = B64_CHARS.indexOf(ch0)
            val c1 = B64_CHARS.indexOf(ch1)
            require(c0 >= 0 && c1 >= 0) { "Invalid Base64 character at index $i" }

            val isPad2 = ch2 == '='
            val isPad3 = ch3 == '='
            if (isPad2 && !isPad3) throw IllegalArgumentException("Invalid Base64 padding at index $i")
            if ((isPad2 || isPad3) && i + 4 < clean.length) {
                throw IllegalArgumentException("Padding only allowed in final Base64 block")
            }

            val c2 = if (isPad2) 0 else B64_CHARS.indexOf(ch2)
            val c3 = if (isPad3) 0 else B64_CHARS.indexOf(ch3)
            require(c2 >= 0 && c3 >= 0) { "Invalid Base64 character at index $i" }

            out[outLen++] = ((c0 shl 2) or (c1 ushr 4)).toByte()
            if (!isPad2) out[outLen++] = (((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte()
            if (!isPad3) out[outLen++] = (((c2 and 0x03) shl 6) or c3).toByte()
            i += 4
        }
        return out.copyOf(outLen)
    }

    /**
     * Scopes `.part` filename by the first 12 hex chars of SHA-256 so two different files
     * with the same name never corrupt each other during resume.
     */
    internal fun partFileName(safeName: String, expectedSha256: String): String {
        val tag = expectedSha256.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }.take(12)
            .ifEmpty { "nosha" }
        return ".$safeName.$tag.part"
    }

    internal fun partMetaFile(partFile: File): File = File(partFile.parentFile, "${partFile.name}.meta")

    private fun writePartMeta(partFile: File, expectedSha256: String, prefixLen: Long, prefixSha256: String) {
        runCatching {
            val json = JSONObject().apply {
                put("expectedSha", expectedSha256.lowercase())
                put("prefixLen", prefixLen)
                put("prefixSha", prefixSha256.lowercase())
            }
            partMetaFile(partFile).writeText(json.toString(), Charsets.UTF_8)
        }
    }

    private fun isPartialPrefixValid(partFile: File, expectedSha256: String): Boolean {
        val metaFile = partMetaFile(partFile)
        if (!metaFile.exists()) return false
        return runCatching {
            val json = JSONObject(metaFile.readText(Charsets.UTF_8))
            val savedExpected = json.optString("expectedSha", "")
            val savedLen = json.optLong("prefixLen", -1L)
            val savedPrefixSha = json.optString("prefixSha", "")
            if (!savedExpected.equals(expectedSha256, ignoreCase = true)) return false
            if (savedLen != partFile.length() || savedLen <= 0L) return false
            val actualPrefixSha = FileInputStream(partFile).use { computeSha256(it) }
            actualPrefixSha.equals(savedPrefixSha, ignoreCase = true)
        }.getOrDefault(false)
    }

    private fun cleanupPartAndMeta(partFile: File) {
        runCatching { partFile.delete() }
        runCatching { partMetaFile(partFile).delete() }
    }

    fun computeSha256(input: InputStream, bufferSize: Int = 64 * 1024): String =
        computeSha256AndSize(input, bufferSize).first

    /**
     * Hash and byte count in one pass. Senders can use the counted size when
     * content providers report no SIZE (or an inaccurate value).
     */
    fun computeSha256AndSize(input: InputStream, bufferSize: Int = 64 * 1024): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(bufferSize)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
            total += read
        }
        return digest.digest().joinToString("") { "%02x".format(it) } to total
    }

    private fun writeEncrypted(
        out: DataOutputStream,
        cipher: LanSessionCipher,
        type: Byte,
        payload: ByteArray
    ) {
        val enc = cipher.encrypt(payload, type)
        FrameCodec.writeFrame(out, enc.frameType, enc.seq, enc.ciphertext)
    }

    private fun readEncrypted(
        input: DataInputStream,
        cipher: LanSessionCipher
    ): Pair<Byte, ByteArray> {
        val wire = FrameCodec.readFrame(input)
        val plain = cipher.decrypt(
            EncryptedFrame(seq = wire.seq, frameType = wire.type, ciphertext = wire.payload)
        )
        return wire.type to plain
    }

    fun sendFiles(
        host: String,
        port: Int,
        senderName: String,
        files: List<Pair<FileItemMeta, () -> InputStream>>,
        chunkBytes: Int = 64 * 1024,
        connectTimeoutMs: Int = 8000,
        onSasReady: (String) -> Unit = {},
        /**
         * Sender-side SAS gate, symmetric with the receiver's accept prompt: called with the
         * receiver's HELLO name and the SAS code after the handshake, before PAIR_REQ is sent.
         * Returning false aborts before the receiver is ever prompted, so a spoofed or wrong
         * peer (whose SAS will not match the one on the intended device) gets no file list.
         * Blocks the sending thread while it waits for the user.
         */
        onConfirmSas: (receiverName: String, sasCode: String) -> Boolean = { _, _ -> true },
        onProgress: (TransferProgress) -> Unit = {}
    ): Boolean {
        require(files.isNotEmpty()) { "No files to send" }
        val safeChunkBytes = chunkBytes.coerceIn(4 * 1024, MAX_CHUNK_BYTES)
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket.soTimeout = TRANSFER_IO_TIMEOUT_MS

        return socket.use { s ->
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

            // 1. Plain HELLO with ephemeral ECDH P-256 public key + random salt
            val ownKeys = LanCrypto.generateEcKeyPair()
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val helloOut = JSONObject().apply {
                put("pub", encodeB64(ownKeys.public.encoded))
                put("salt", encodeB64(salt))
                put("name", senderName)
            }
            FrameCodec.writeFrame(out, FrameCodec.TYPE_HELLO, 0L, helloOut.toString().toByteArray(Charsets.UTF_8))

            val peerHelloFrame = FrameCodec.readFrame(input)
            require(peerHelloFrame.type == FrameCodec.TYPE_HELLO) { "Expected HELLO from receiver" }
            val peerHello = JSONObject(String(peerHelloFrame.payload, Charsets.UTF_8))
            val peerPubBytes = decodeB64(peerHello.getString("pub"))
            val peerPub = LanCrypto.decodePublicKey(peerPubBytes)

            val sas = LanCrypto.deriveSasCode(ownKeys.public.encoded, peerPubBytes, salt)
            onSasReady(sas)

            // The name is peer-controlled text: one line, capped, for the confirm dialog.
            val receiverName = peerHello.optString("name", "")
                .replace(Regex("[\\x00-\\x1F\\x7F]"), " ")
                .trim()
                .take(48)
                .ifEmpty { host }
            if (!onConfirmSas(receiverName, sas)) {
                onProgress(TransferProgress(false, "SEND", "", 0, files.sumOf { it.first.size }, 0, "전송을 취소했습니다."))
                return false
            }

            val shared = LanCrypto.deriveSharedSecret(ownKeys, peerPub)
            val (s2rKey, r2sKey) = LanCrypto.deriveDirectionalKeys(shared, salt)
            val cipher = LanSessionCipher(sendKey = s2rKey, recvKey = r2sKey, roleSalt = LanCrypto.ROLE_SENDER)

            cipher.use {
                // 2. Encrypted PAIR_REQ
                val filesArr = JSONArray()
                var grandTotal = 0L
                files.forEach { (meta, _) ->
                    require(meta.size in 0..MAX_FILE_BYTES) { "Invalid file size: ${meta.size}" }
                    grandTotal += meta.size
                    filesArr.put(JSONObject().apply {
                        put("name", meta.name)
                        put("size", meta.size)
                        put("sha256", meta.sha256)
                        put("mime", meta.mimeType)
                    })
                }
                val pairReq = JSONObject().apply {
                    put("name", senderName)
                    put("totalBytes", grandTotal)
                    put("files", filesArr)
                }
                writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_REQ, pairReq.toString().toByteArray(Charsets.UTF_8))

                // Allow receiver up to 60s to tap Accept/Reject without premature sender timeout.
                s.soTimeout = PAIR_WAIT_TIMEOUT_MS.toInt()
                val (respType, _) = readEncrypted(input, cipher)
                s.soTimeout = TRANSFER_IO_TIMEOUT_MS
                if (respType != FrameCodec.TYPE_PAIR_ACCEPT) {
                    onProgress(TransferProgress(false, "SEND", "", 0, grandTotal, 0, "상대방이 거절했습니다."))
                    return false
                }

                // 3. Stream each file with resume offset accurately reflected in progress
                var totalSent = 0L
                val startedAt = System.currentTimeMillis()
                for ((meta, openStream) in files) {
                    val metaJson = JSONObject().apply {
                        put("name", meta.name)
                        put("size", meta.size)
                        put("sha256", meta.sha256)
                    }
                    writeEncrypted(out, cipher, FrameCodec.TYPE_FILE_META, metaJson.toString().toByteArray(Charsets.UTF_8))

                    val (readyType, readyBytes) = readEncrypted(input, cipher)
                    require(readyType == FrameCodec.TYPE_FILE_READY) { "Expected FILE_READY" }
                    val startOffset = JSONObject(String(readyBytes, Charsets.UTF_8))
                        .optLong("offset", 0L)
                        .coerceIn(0L, meta.size)

                    totalSent += startOffset
                    openStream().use { fis ->
                        if (startOffset > 0) {
                            var remaining = startOffset
                            while (remaining > 0) {
                                val skipped = fis.skip(remaining)
                                if (skipped <= 0) {
                                    if (fis.read() < 0) break
                                    remaining--
                                } else {
                                    remaining -= skipped
                                }
                            }
                        }
                        val buf = ByteArray(safeChunkBytes)
                        var sentForFile = startOffset
                        while (true) {
                            val read = fis.read(buf)
                            if (read <= 0) break
                            val chunk = if (read == buf.size) buf else buf.copyOf(read)
                            writeEncrypted(out, cipher, FrameCodec.TYPE_FILE_CHUNK, chunk)
                            sentForFile += read
                            totalSent += read
                            val elapsedSec = maxOf(0.05, (System.currentTimeMillis() - startedAt) / 1000.0)
                            onProgress(
                                TransferProgress(
                                    active = true,
                                    direction = "SEND",
                                    fileName = meta.name,
                                    transferredBytes = totalSent.coerceAtMost(grandTotal),
                                    totalBytes = grandTotal,
                                    speedBytesPerSec = (totalSent / elapsedSec).toLong(),
                                    statusText = "전송 중: ${meta.name}"
                                )
                            )
                        }
                        check(sentForFile == meta.size) {
                            "Source stream shorter than declared size for ${meta.name}: $sentForFile < ${meta.size}"
                        }
                    }

                    val (ackType, ackPayload) = readEncrypted(input, cipher)
                    require(ackType == FrameCodec.TYPE_FILE_ACK) { "Expected FILE_ACK" }
                    val ok = JSONObject(String(ackPayload, Charsets.UTF_8)).optBoolean("ok", false)
                    if (!ok) {
                        onProgress(TransferProgress(false, "SEND", meta.name, totalSent, grandTotal, 0, "검증 실패: ${meta.name}"))
                        return false
                    }
                }

                writeEncrypted(out, cipher, FrameCodec.TYPE_SESSION_DONE, "{}".toByteArray(Charsets.UTF_8))
                onProgress(TransferProgress(false, "SEND", "", grandTotal, grandTotal, 0, "전송 완료 (${files.size}개)"))
                true
            }
        }
    }

    /**
     * Receiver side:
     * - Cross-checks FILE_META against approved PAIR_REQ
     * - Uses SHA-256-scoped `.part` files so same-name different-content files never mix
     * - Rejects chunks overflowing declared size
     * - Verifies SHA-256 before calling [onCommitFile] (which supports both File & SAF treeUri!)
     */
    fun handleIncomingConnection(
        socket: Socket,
        receiverName: String,
        stagingDir: File,
        onPairRequest: (IncomingPairRequest) -> Boolean,
        // Returns true when the commit fell back from the user's chosen folder, so the
        // completion notice can say so for this file (not whichever file finishes next).
        onCommitFile: (stagedFile: File, safeName: String, mimeType: String) -> Boolean = { staged, safeName, _ ->
            val finalFile = uniqueFile(stagingDir, safeName)
            if (!staged.renameTo(finalFile)) {
                staged.copyTo(finalFile, overwrite = true)
                staged.delete()
            }
            false
        },
        onFileCommitted: (file: File, fellBack: Boolean) -> Unit = { _, _ -> },
        onProgress: (TransferProgress) -> Unit = {}
    ): Boolean {
        if (!stagingDir.exists()) stagingDir.mkdirs()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.soTimeout = TRANSFER_IO_TIMEOUT_MS

        return socket.use { s ->
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

            // 1. Plain HELLO
            val peerHelloFrame = FrameCodec.readFrame(input)
            require(peerHelloFrame.type == FrameCodec.TYPE_HELLO) { "Expected HELLO from sender" }
            val peerHello = JSONObject(String(peerHelloFrame.payload, Charsets.UTF_8))
            val peerPubBytes = decodeB64(peerHello.getString("pub"))
            val salt = decodeB64(peerHello.getString("salt"))
            require(salt.size in 16..64) { "Invalid session salt length" }
            val peerPub = LanCrypto.decodePublicKey(peerPubBytes)

            val ownKeys = LanCrypto.generateEcKeyPair()
            val helloReply = JSONObject().apply {
                put("pub", encodeB64(ownKeys.public.encoded))
                put("name", receiverName)
            }
            FrameCodec.writeFrame(out, FrameCodec.TYPE_HELLO, 0L, helloReply.toString().toByteArray(Charsets.UTF_8))

            val sas = LanCrypto.deriveSasCode(peerPubBytes, ownKeys.public.encoded, salt)
            val shared = LanCrypto.deriveSharedSecret(ownKeys, peerPub)
            val (s2rKey, r2sKey) = LanCrypto.deriveDirectionalKeys(shared, salt)
            val cipher = LanSessionCipher(sendKey = r2sKey, recvKey = s2rKey, roleSalt = LanCrypto.ROLE_RECEIVER)

            cipher.use {
                // 2. Decrypt PAIR_REQ and validate metadata bounds. The sender may still be
                // looking at its SAS confirm dialog, so allow the pair-wait window here too
                // instead of the shorter transfer IO timeout.
                s.soTimeout = PAIR_WAIT_TIMEOUT_MS.toInt()
                val (reqType, reqPayload) = readEncrypted(input, cipher)
                s.soTimeout = TRANSFER_IO_TIMEOUT_MS
                require(reqType == FrameCodec.TYPE_PAIR_REQ) { "Expected PAIR_REQ" }
                val reqJson = JSONObject(String(reqPayload, Charsets.UTF_8))
                val arr = reqJson.getJSONArray("files")
                require(arr.length() in 1..MAX_FILE_COUNT) { "Invalid file count: ${arr.length()}" }

                val approvedFiles = mutableListOf<FileItemMeta>()
                var computedTotal = 0L
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val size = o.getLong("size")
                    require(size in 0..MAX_FILE_BYTES) { "Invalid file size: $size" }
                    computedTotal += size
                    approvedFiles.add(
                        FileItemMeta(
                            name = FrameCodec.sanitizeFileName(o.getString("name")),
                            size = size,
                            sha256 = o.getString("sha256").lowercase(),
                            mimeType = sanitizeMimeType(o.optString("mime", "application/octet-stream"))
                        )
                    )
                }

                val incoming = IncomingPairRequest(
                    // Peer-controlled text shown in a dialog/notification: one line, capped.
                    senderName = reqJson.optString("name", "Android")
                        .replace(Regex("[\\x00-\\x1F\\x7F]"), " ")
                        .trim()
                        .take(48)
                        .ifEmpty { "Android" },
                    sasCode = sas,
                    files = approvedFiles,
                    totalBytes = computedTotal,
                    senderAddress = s.inetAddress?.hostAddress ?: ""
                )

                val accepted = onPairRequest(incoming)
                if (!accepted) {
                    writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_REJECT, "{}".toByteArray(Charsets.UTF_8))
                    return false
                }
                writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_ACCEPT, "{}".toByteArray(Charsets.UTF_8))

                // 3. Receive each file strictly matching approved PAIR_REQ entry
                var totalReceived = 0L
                val startedAt = System.currentTimeMillis()
                for (expectedMeta in approvedFiles) {
                    val (metaType, metaPayload) = readEncrypted(input, cipher)
                    require(metaType == FrameCodec.TYPE_FILE_META) { "Expected FILE_META" }
                    val metaJson = JSONObject(String(metaPayload, Charsets.UTF_8))
                    val safeName = FrameCodec.sanitizeFileName(metaJson.getString("name"))
                    val fileSize = metaJson.getLong("size")
                    val expectedSha = metaJson.getString("sha256").lowercase()

                    require(safeName == expectedMeta.name && fileSize == expectedMeta.size && expectedSha == expectedMeta.sha256) {
                        "FILE_META does not match approved PAIR_REQ entry"
                    }

                    val partFile = File(stagingDir, partFileName(safeName, expectedSha))
                    val resumeOffset = when {
                        partFile.exists() && partFile.length() == fileSize -> {
                            val cachedSha = runCatching { FileInputStream(partFile).use { computeSha256(it) } }.getOrNull()
                            if (cachedSha != null && cachedSha.equals(expectedSha, ignoreCase = true)) {
                                fileSize
                            } else {
                                cleanupPartAndMeta(partFile)
                                0L
                            }
                        }
                        partFile.exists() && partFile.length() in 1 until fileSize -> {
                            if (isPartialPrefixValid(partFile, expectedSha)) {
                                partFile.length()
                            } else {
                                cleanupPartAndMeta(partFile)
                                0L
                            }
                        }
                        else -> {
                            if (partFile.exists()) cleanupPartAndMeta(partFile)
                            0L
                        }
                    }

                    writeEncrypted(
                        out,
                        cipher,
                        FrameCodec.TYPE_FILE_READY,
                        JSONObject().put("offset", resumeOffset).toString().toByteArray(Charsets.UTF_8)
                    )

                    var fileBytes = resumeOffset
                    totalReceived += resumeOffset
                    try {
                        FileOutputStream(partFile, resumeOffset > 0L).use { fos ->
                            while (fileBytes < fileSize) {
                                val (chunkType, chunk) = readEncrypted(input, cipher)
                                require(chunkType == FrameCodec.TYPE_FILE_CHUNK) { "Expected FILE_CHUNK" }
                                val remaining = fileSize - fileBytes
                                require(chunk.size.toLong() <= remaining) {
                                    "Received chunk exceeds declared file size ($fileSize)"
                                }
                                fos.write(chunk)
                                fileBytes += chunk.size
                                totalReceived += chunk.size
                                val elapsedSec = maxOf(0.05, (System.currentTimeMillis() - startedAt) / 1000.0)
                                onProgress(
                                    TransferProgress(
                                        active = true,
                                        direction = "RECV",
                                        fileName = safeName,
                                        transferredBytes = totalReceived,
                                        totalBytes = computedTotal,
                                        speedBytesPerSec = (totalReceived / elapsedSec).toLong(),
                                        statusText = "수신 중: $safeName"
                                    )
                                )
                            }
                            fos.fd.sync()
                        }
                    } catch (e: Exception) {
                        // Persist partial prefix SHA-256 so the next resume can verify it safely.
                        if (partFile.exists() && partFile.length() in 1 until fileSize) {
                            runCatching {
                                val prefixSha = FileInputStream(partFile).use { computeSha256(it) }
                                writePartMeta(partFile, expectedSha, partFile.length(), prefixSha)
                            }
                        }
                        throw e
                    }

                    val actualSha = FileInputStream(partFile).use { computeSha256(it) }
                    val ok = actualSha.equals(expectedSha, ignoreCase = true)
                    if (ok) {
                        val fellBack = onCommitFile(partFile, safeName, expectedMeta.mimeType)
                        runCatching { partMetaFile(partFile).delete() }
                        onFileCommitted(partFile, fellBack)
                    } else {
                        cleanupPartAndMeta(partFile)
                    }

                    writeEncrypted(
                        out,
                        cipher,
                        FrameCodec.TYPE_FILE_ACK,
                        JSONObject().put("ok", ok).put("sha256", actualSha).toString().toByteArray(Charsets.UTF_8)
                    )
                    if (!ok) return false
                }

                runCatching { readEncrypted(input, cipher) }
                onProgress(TransferProgress(false, "RECV", "", computedTotal, computedTotal, 0, "수신 완료 (${approvedFiles.size}개)"))
                true
            }
        }
    }

    internal fun uniqueFile(dir: File, safeName: String): File {
        var candidate = File(dir, safeName)
        if (!candidate.exists()) return candidate
        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val ext = if (dot > 0) safeName.substring(dot) else ""
        var i = 1
        while (candidate.exists() && i < 999) {
            candidate = File(dir, "$stem ($i)$ext")
            i++
        }
        return candidate
    }
}

class TransferServer(
    private val port: Int,
    private val receiverNameProvider: () -> String,
    private val stagingDirProvider: () -> File,
    private val onPairRequest: (IncomingPairRequest) -> Boolean,
    private val onCommitFile: (stagedFile: File, safeName: String, mimeType: String) -> Boolean,
    private val onFileCommitted: (file: File, fellBack: Boolean) -> Unit,
    private val onProgress: (TransferProgress) -> Unit,
    private val maxConcurrent: Int = 4,
    /** Bind/accept failures the user should hear about (e.g. the port is already taken). */
    private val onError: (Throwable) -> Unit = {}
) {
    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(maxConcurrent)
    private val slots = Semaphore(maxConcurrent)

    // Connected clients, so stop() can actually cut in-flight sessions instead of only
    // closing the listening socket and leaving handler threads blocked on socket reads
    // (shutdownNow cannot interrupt a blocking read; closing the socket can).
    private val clients: MutableSet<Socket> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())

    fun startLoop() {
        running = true
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
        } catch (e: Exception) {
            running = false
            onError(e)
            return
        }
        serverSocket = ss
        if (!running) {
            // stop() raced the bind: do not leak a listening socket nobody owns.
            runCatching { ss.close() }
            serverSocket = null
            return
        }
        while (running) {
            try {
                val client = ss.accept()
                if (!slots.tryAcquire()) {
                    // Reject excess spam connections immediately without stalling accept().
                    runCatching { client.close() }
                    continue
                }
                clients.add(client)
                pool.execute {
                    try {
                        TransferProtocol.handleIncomingConnection(
                            socket = client,
                            receiverName = receiverNameProvider(),
                            stagingDir = stagingDirProvider(),
                            onPairRequest = onPairRequest,
                            onCommitFile = onCommitFile,
                            onFileCommitted = onFileCommitted,
                            onProgress = onProgress
                        )
                    } catch (_: Exception) {
                        runCatching { client.close() }
                    } finally {
                        clients.remove(client)
                        slots.release()
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                // A transient accept failure should not spin silently forever: if the
                // listening socket itself is dead, report it and stop the loop.
                if (ss.isClosed) {
                    running = false
                    onError(e)
                    break
                }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        // Closing client sockets unblocks handler threads parked in readFrame/readEncrypted.
        clients.forEach { runCatching { it.close() } }
        pool.shutdownNow()
        runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
    }
}
