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
    val totalBytes: Long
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
 * HELLO(ECDH P-256 + salt) -> AES-256-GCM session -> PAIR_REQ/ACCEPT(6-digit SAS)
 * -> FILE_META -> FILE_READY(resume offset) -> FILE_CHUNK stream -> SHA-256 -> FILE_ACK
 */
object TransferProtocol {

    // Pure-Kotlin RFC 4648 Base64: safe on Android API 22 (Galaxy Tab A6 7.0) AND JVM unit tests.
    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private fun encodeB64(bytes: ByteArray): String {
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

    private fun decodeB64(s: String): ByteArray {
        val clean = s.filterNot { it == '\n' || it == '\r' || it == ' ' }
        val out = ByteArray((clean.length * 3) / 4)
        var outLen = 0
        var i = 0
        while (i + 3 < clean.length) {
            val c0 = B64_CHARS.indexOf(clean[i])
            val c1 = B64_CHARS.indexOf(clean[i + 1])
            val c2 = if (clean[i + 2] == '=') -1 else B64_CHARS.indexOf(clean[i + 2])
            val c3 = if (clean[i + 3] == '=') -1 else B64_CHARS.indexOf(clean[i + 3])
            out[outLen++] = ((c0 shl 2) or (c1 ushr 4)).toByte()
            if (c2 >= 0) out[outLen++] = (((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte()
            if (c3 >= 0) out[outLen++] = (((c2 and 0x03) shl 6) or c3).toByte()
            i += 4
        }
        return out.copyOf(outLen)
    }

    fun computeSha256(input: InputStream, bufferSize: Int = 64 * 1024): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(bufferSize)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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

    /**
     * Sender side: connects to receiver, completes ECDH + SAS pairing, streams all files.
     */
    fun sendFiles(
        host: String,
        port: Int,
        senderName: String,
        files: List<Pair<FileItemMeta, () -> InputStream>>,
        chunkBytes: Int = 64 * 1024,
        connectTimeoutMs: Int = 8000,
        onSasReady: (String) -> Unit = {},
        onProgress: (TransferProgress) -> Unit = {}
    ): Boolean {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket.soTimeout = 30_000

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

            val shared = LanCrypto.deriveSharedSecret(ownKeys, peerPub)
            val (s2rKey, r2sKey) = LanCrypto.deriveDirectionalKeys(shared, salt)
            val cipher = LanSessionCipher(sendKey = s2rKey, recvKey = r2sKey, roleSalt = LanCrypto.ROLE_SENDER)

            cipher.use {
                // 2. Encrypted PAIR_REQ
                val filesArr = JSONArray()
                var grandTotal = 0L
                files.forEach { (meta, _) ->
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

                val (respType, _) = readEncrypted(input, cipher)
                if (respType != FrameCodec.TYPE_PAIR_ACCEPT) {
                    onProgress(TransferProgress(false, "SEND", "", 0, grandTotal, 0, "상대방이 거절했습니다."))
                    return false
                }

                // 3. Stream each file with resume offset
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
                    val startOffset = JSONObject(String(readyBytes, Charsets.UTF_8)).optLong("offset", 0L)

                    openStream().use { fis ->
                        if (startOffset > 0) {
                            var remaining = startOffset
                            while (remaining > 0) {
                                val skipped = fis.skip(remaining)
                                if (skipped <= 0) break
                                remaining -= skipped
                            }
                        }
                        val buf = ByteArray(chunkBytes)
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
                                    transferredBytes = totalSent,
                                    totalBytes = grandTotal,
                                    speedBytesPerSec = (totalSent / elapsedSec).toLong(),
                                    statusText = "전송 중: ${meta.name}"
                                )
                            )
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
     * Receiver side: handles one incoming connection inside TransferForegroundService or tests.
     * Writes into `.part` temp files inside [targetDir], supports resume offset, verifies SHA-256,
     * and atomically renames upon success.
     */
    fun handleIncomingConnection(
        socket: Socket,
        receiverName: String,
        targetDir: File,
        onPairRequest: (IncomingPairRequest) -> Boolean,
        onFileCommitted: (File) -> Unit = {},
        onProgress: (TransferProgress) -> Unit = {}
    ): Boolean {
        if (!targetDir.exists()) targetDir.mkdirs()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.soTimeout = 30_000

        return socket.use { s ->
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))

            // 1. Plain HELLO
            val peerHelloFrame = FrameCodec.readFrame(input)
            require(peerHelloFrame.type == FrameCodec.TYPE_HELLO) { "Expected HELLO from sender" }
            val peerHello = JSONObject(String(peerHelloFrame.payload, Charsets.UTF_8))
            val peerPubBytes = decodeB64(peerHello.getString("pub"))
            val salt = decodeB64(peerHello.getString("salt"))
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
                // 2. Decrypt PAIR_REQ and ask user
                val (reqType, reqPayload) = readEncrypted(input, cipher)
                require(reqType == FrameCodec.TYPE_PAIR_REQ) { "Expected PAIR_REQ" }
                val reqJson = JSONObject(String(reqPayload, Charsets.UTF_8))
                val arr = reqJson.getJSONArray("files")
                val files = mutableListOf<FileItemMeta>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    files.add(
                        FileItemMeta(
                            name = FrameCodec.sanitizeFileName(o.getString("name")),
                            size = o.getLong("size"),
                            sha256 = o.getString("sha256"),
                            mimeType = o.optString("mime", "application/octet-stream")
                        )
                    )
                }
                val totalBytes = reqJson.optLong("totalBytes", files.sumOf { it.size })
                val incoming = IncomingPairRequest(
                    senderName = reqJson.optString("name", "Android"),
                    sasCode = sas,
                    files = files,
                    totalBytes = totalBytes
                )

                val accepted = onPairRequest(incoming)
                if (!accepted) {
                    writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_REJECT, "{}".toByteArray(Charsets.UTF_8))
                    return false
                }
                writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_ACCEPT, "{}".toByteArray(Charsets.UTF_8))

                // 3. Receive each file into .part -> verify SHA-256 -> atomic rename
                var totalReceived = 0L
                val startedAt = System.currentTimeMillis()
                repeat(files.size) {
                    val (metaType, metaPayload) = readEncrypted(input, cipher)
                    require(metaType == FrameCodec.TYPE_FILE_META) { "Expected FILE_META" }
                    val metaJson = JSONObject(String(metaPayload, Charsets.UTF_8))
                    val safeName = FrameCodec.sanitizeFileName(metaJson.getString("name"))
                    val fileSize = metaJson.getLong("size")
                    val expectedSha = metaJson.getString("sha256")

                    val partFile = File(targetDir, "$safeName.part")
                    val resumeOffset = if (partFile.exists() && partFile.length() in 1 until fileSize) {
                        partFile.length()
                    } else {
                        if (partFile.exists()) partFile.delete()
                        0L
                    }

                    writeEncrypted(
                        out,
                        cipher,
                        FrameCodec.TYPE_FILE_READY,
                        JSONObject().put("offset", resumeOffset).toString().toByteArray(Charsets.UTF_8)
                    )

                    var fileBytes = resumeOffset
                    totalReceived += resumeOffset
                    FileOutputStream(partFile, resumeOffset > 0L).use { fos ->
                        while (fileBytes < fileSize) {
                            val (chunkType, chunk) = readEncrypted(input, cipher)
                            require(chunkType == FrameCodec.TYPE_FILE_CHUNK) { "Expected FILE_CHUNK" }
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
                                    totalBytes = totalBytes,
                                    speedBytesPerSec = (totalReceived / elapsedSec).toLong(),
                                    statusText = "수신 중: $safeName"
                                )
                            )
                        }
                        fos.fd.sync()
                    }

                    val actualSha = FileInputStream(partFile).use { computeSha256(it) }
                    val ok = actualSha.equals(expectedSha, ignoreCase = true)
                    if (ok) {
                        val finalFile = uniqueFile(targetDir, safeName)
                        if (!partFile.renameTo(finalFile)) {
                            partFile.copyTo(finalFile, overwrite = true)
                            partFile.delete()
                        }
                        onFileCommitted(finalFile)
                    } else {
                        partFile.delete()
                    }

                    writeEncrypted(
                        out,
                        cipher,
                        FrameCodec.TYPE_FILE_ACK,
                        JSONObject().put("ok", ok).put("sha256", actualSha).toString().toByteArray(Charsets.UTF_8)
                    )
                    if (!ok) return false
                }

                // Consume SESSION_DONE
                runCatching { readEncrypted(input, cipher) }
                onProgress(TransferProgress(false, "RECV", "", totalBytes, totalBytes, 0, "수신 완료 (${files.size}개)"))
                true
            }
        }
    }

    private fun uniqueFile(dir: File, safeName: String): File {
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

/**
 * Lightweight background TCP server accepting incoming transfers one session at a time.
 */
class TransferServer(
    private val port: Int,
    private val receiverNameProvider: () -> String,
    private val targetDirProvider: () -> File,
    private val onPairRequest: (IncomingPairRequest) -> Boolean,
    private val onFileCommitted: (File) -> Unit,
    private val onProgress: (TransferProgress) -> Unit
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null

    fun startLoop() {
        running = true
        val ss = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        serverSocket = ss
        while (running) {
            try {
                val client = ss.accept()
                TransferProtocol.handleIncomingConnection(
                    socket = client,
                    receiverName = receiverNameProvider(),
                    targetDir = targetDirProvider(),
                    onPairRequest = onPairRequest,
                    onFileCommitted = onFileCommitted,
                    onProgress = onProgress
                )
            } catch (_: Exception) {
                if (!running) break
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}
