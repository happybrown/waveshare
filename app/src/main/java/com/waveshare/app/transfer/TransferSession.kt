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
import java.io.FilterInputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Best-effort warning log. `android.util.Log` does not exist on a plain JVM (unit tests), so
 * the call is guarded and tests never fail because of logging.
 */
internal fun transferLogWarn(tag: String, message: String, error: Throwable? = null) {
    runCatching { android.util.Log.w(tag, message, error) }
}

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
 * Input stream with a total stage deadline. `Socket.soTimeout` only bounds
 * each individual read, so a slow-drip peer resets it forever; here every
 * read also checks [deadlineMs] and shrinks the socket timeout to the time
 * left, so the stage ends at the deadline however slowly bytes arrive.
 */
internal class DeadlineInputStream(
    private val socket: Socket,
    input: InputStream
) : FilterInputStream(input) {
    @Volatile var deadlineMs: Long = Long.MAX_VALUE

    fun arm(durationMs: Long) {
        deadlineMs = System.currentTimeMillis() + durationMs
    }

    private fun checkDeadline() {
        val remaining = deadlineMs - System.currentTimeMillis()
        if (remaining <= 0L) throw SocketTimeoutException("Stage deadline exceeded")
        socket.soTimeout = minOf(remaining, Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
    }

    override fun read(): Int {
        checkDeadline()
        return super.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        checkDeadline()
        return super.read(b, off, len)
    }
}

/**
 * Full M2 encrypted TCP transfer protocol:
 * HELLO commit/reveal (handshake v3, see [LanCrypto.HANDSHAKE_VERSION]: both peers commit to
 * H(role ‖ ECDH P-256 public key ‖ nonce) before revealing key+nonce, so neither side -- and no
 * MITM -- can grind values against the SAS) -> AES-256-GCM directional session keyed with a
 * transcript-bound HKDF salt -> PAIR_REQ/ACCEPT(6-digit SAS over the same transcript)
 * -> FILE_META (cross-checked against PAIR_REQ) -> FILE_READY(sha256-scoped resume offset)
 * -> FILE_CHUNK stream (capped to declared size) -> SHA-256 verify -> atomic commit -> FILE_ACK
 *
 * Handshake v3 breaks wire compatibility with v2 (sender-chosen salt): a v2 peer's HELLO has no
 * "v"/"commit" fields and is rejected, and a v2 peer likewise cannot parse the v3 HELLO.
 */
object TransferProtocol {

    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val MAX_FILE_COUNT = 1000
    private const val MAX_FILE_BYTES = 20L * 1024 * 1024 * 1024 // 20 GB safety cap
    internal const val MAX_CHUNK_BYTES = 1024 * 1024 // 1 MB (comfortably below 2 MB frame cap)
    /** While receiving, persist `.part.meta` at least this often so a hard kill can still resume. */
    internal const val PART_META_INTERVAL_BYTES = 16L * 1024 * 1024
    private const val TRANSFER_IO_TIMEOUT_MS = 30_000

    /** Total cap for one transfer (all files together), not just per file. */
    internal const val MAX_TOTAL_BYTES = 40L * 1024 * 1024 * 1024 // 40 GB

    // Stage deadlines: soTimeout alone is a per-read inactivity timeout, so a
    // peer dripping one byte at a time could hold a receive slot forever
    // (slowloris). Each stage also gets a total deadline enforced by
    // DeadlineInputStream, after which the session is cut.
    internal const val HANDSHAKE_DEADLINE_MS = 30_000L
    internal const val PAIR_DEADLINE_MS = 80_000L // sender SAS dialog / receiver prompt window
    /** No chunk progress for this long ends the session (empty chunks do not reset it). */
    internal const val CHUNK_PROGRESS_DEADLINE_MS = 60_000L
    internal const val MAX_EMPTY_CHUNKS = 100
    private const val PROGRESS_THROTTLE_MS = 250L

    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    /** A declared SHA-256 must be 64 lowercase hex chars; anything else is refused up front. */
    internal fun isValidSha256(raw: String): Boolean = SHA256_REGEX.matches(raw.lowercase())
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

    // Canonical `.part` files currently being written by a receive session. Two
    // sessions receiving the same name+SHA would otherwise truncate/append the
    // same `.part` and corrupt each other (and a failure would delete the other
    // session's partial). The first session claims the canonical name — keeping
    // resume across retries — and a concurrent duplicate stages into a
    // session-unique `.part` instead of waiting (the sender's IO timeout would
    // kill a queued session) or sharing the file.
    private val claimedPartFiles: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    internal fun claimPartFile(partFile: File): Boolean =
        claimedPartFiles.add(partFile.absolutePath)

    internal fun releasePartFile(partFile: File) {
        claimedPartFiles.remove(partFile.absolutePath)
    }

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

    /**
     * Returns the prefix length of [partFile] that is safe to resume from, or null when the
     * `.part.meta` sidecar is missing or stale.
     *
     * The sidecar is now written periodically while receiving ([PART_META_INTERVAL_BYTES]) so
     * a hard process kill still leaves a usable prefix. Such a kill can leave extra bytes in
     * the part file that were written after the last snapshot: they carry no verified prefix
     * hash, so they are truncated away and the resume restarts at the snapshot point.
     */
    private fun validResumePrefixLen(partFile: File, expectedSha256: String): Long? {
        val metaFile = partMetaFile(partFile)
        if (!metaFile.exists()) return null
        val json = runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        val savedExpected = json.optString("expectedSha", "")
        val savedLen = json.optLong("prefixLen", -1L)
        val savedPrefixSha = json.optString("prefixSha", "")
        if (!savedExpected.equals(expectedSha256, ignoreCase = true)) return null
        if (savedLen <= 0L || savedLen > partFile.length()) return null
        val actualPrefixSha = runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(partFile).use { fis ->
                val buf = ByteArray(64 * 1024)
                var remaining = savedLen
                while (remaining > 0L) {
                    val read = fis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                    remaining -= read
                }
                check(remaining == 0L) { "part file shorter than meta prefix" }
            }
            hex(digest.digest())
        }.getOrNull() ?: return null
        if (!actualPrefixSha.equals(savedPrefixSha, ignoreCase = true)) return null
        if (partFile.length() > savedLen) {
            val truncated = runCatching {
                java.io.RandomAccessFile(partFile, "rw").use { it.setLength(savedLen) }
            }.isSuccess
            if (!truncated || partFile.length() != savedLen) return null
        }
        return savedLen
    }

    private fun cleanupPartAndMeta(partFile: File) {
        runCatching { partFile.delete() }
        runCatching { partMetaFile(partFile).delete() }
    }

    fun computeSha256(input: InputStream, bufferSize: Int = 64 * 1024): String =
        computeSha256AndSize(input, bufferSize).first

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** SHA-256 of everything fed so far, without disturbing the running digest (null if unsupported). */
    private fun digestSnapshotHex(digest: MessageDigest): String? =
        runCatching { hex((digest.clone() as MessageDigest).digest()) }.getOrNull()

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

    private fun writeHello(out: DataOutputStream, hello: JSONObject) {
        FrameCodec.writeFrame(out, FrameCodec.TYPE_HELLO, 0L, hello.toString().toByteArray(Charsets.UTF_8))
    }

    private fun readHello(input: DataInputStream): JSONObject {
        val frame = FrameCodec.readFrame(input)
        require(frame.type == FrameCodec.TYPE_HELLO) { "Expected HELLO from peer" }
        val hello = JSONObject(String(frame.payload, Charsets.UTF_8))
        // No downgrade: anything but the current handshake version (including a
        // v2 HELLO with no "v" at all) aborts before keys or names are trusted.
        require(hello.optInt("v", -1) == LanCrypto.HANDSHAKE_VERSION) {
            "Unsupported handshake version: ${hello.opt("v")} (expected ${LanCrypto.HANDSHAKE_VERSION}); update the app on both devices"
        }
        return hello
    }

    private fun decodeFixedField(hello: JSONObject, field: String, size: Int): ByteArray {
        val bytes = decodeB64(hello.getString(field))
        require(bytes.size == size) { "Invalid $field length: ${bytes.size}" }
        return bytes
    }

    /**
     * Peer's announced device name, bound verbatim into the transcript. Only its
     * size is policed here; display code sanitizes its own copy.
     */
    private fun peerNameField(hello: JSONObject): String {
        val name = hello.optString("name", "")
        require(name.toByteArray(Charsets.UTF_8).size <= LanCrypto.MAX_NAME_BYTES) {
            "Peer device name too long"
        }
        return name
    }

    /**
     * This device's announced name, cut to [LanCrypto.MAX_NAME_BYTES] UTF-8 bytes
     * (never splitting a code point) before the session starts. The peer rejects
     * a longer HELLO name and [LanCrypto.buildTranscript] requires the bound name
     * to fit, so an over-long local name (user-renamed device) must be truncated
     * once here and that same value used for the HELLO, the transcript and
     * PAIR_REQ -- truncating only one of them would desync the SAS / name check.
     */
    internal fun ownNameField(name: String): String =
        FrameCodec.truncateUtf8(name, LanCrypto.MAX_NAME_BYTES)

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
        val ownName = ownNameField(senderName)
        require(files.isNotEmpty()) { "No files to send" }
        val safeChunkBytes = chunkBytes.coerceIn(4 * 1024, MAX_CHUNK_BYTES)
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket.soTimeout = TRANSFER_IO_TIMEOUT_MS

        return socket.use { s ->
            val deadlineIn = DeadlineInputStream(s, s.getInputStream())
            val input = DataInputStream(BufferedInputStream(deadlineIn))
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            deadlineIn.arm(HANDSHAKE_DEADLINE_MS)

            // 1. Handshake v3, commit phase: exchange H(role ‖ pub ‖ nonce) + name
            // before either side reveals its key, so the SAS cannot be ground.
            val ownKeys = LanCrypto.generateEcKeyPair()
            val ownNonce = ByteArray(LanCrypto.NONCE_BYTES).also { SecureRandom().nextBytes(it) }
            writeHello(out, JSONObject().apply {
                put("v", LanCrypto.HANDSHAKE_VERSION)
                put(
                    "commit",
                    encodeB64(LanCrypto.commitment(LanCrypto.ROLE_SENDER, ownKeys.public.encoded, ownNonce))
                )
                put("name", ownName)
            })

            val peerCommitHello = readHello(input)
            val peerCommit = decodeFixedField(peerCommitHello, "commit", LanCrypto.COMMITMENT_BYTES)
            val peerName = peerNameField(peerCommitHello)

            // 2. Reveal phase: sender reveals first; the receiver reveals only
            // after verifying our commitment, and we verify theirs in turn.
            writeHello(out, JSONObject().apply {
                put("v", LanCrypto.HANDSHAKE_VERSION)
                put("pub", encodeB64(ownKeys.public.encoded))
                put("nonce", encodeB64(ownNonce))
            })
            val peerReveal = readHello(input)
            val peerPubBytes = decodeB64(peerReveal.getString("pub"))
            val peerNonce = decodeFixedField(peerReveal, "nonce", LanCrypto.NONCE_BYTES)
            val peerPub = LanCrypto.decodePublicKey(peerPubBytes)
            require(
                LanCrypto.verifyCommitment(peerCommit, LanCrypto.ROLE_RECEIVER, peerPubBytes, peerNonce)
            ) { "Receiver key commitment mismatch; aborting handshake" }

            val transcript = LanCrypto.buildTranscript(
                senderName = ownName,
                receiverName = peerName,
                senderPublicKeyEncoded = ownKeys.public.encoded,
                senderNonce = ownNonce,
                receiverPublicKeyEncoded = peerPubBytes,
                receiverNonce = peerNonce
            )
            val sas = LanCrypto.deriveSasCode(transcript)
            onSasReady(sas)

            // The name is peer-controlled text: one line, capped, for the confirm dialog.
            // (The transcript above binds the verbatim name, not this display copy.)
            val receiverName = peerName
                .replace(Regex("[\\x00-\\x1F\\x7F]"), " ")
                .trim()
                .take(48)
                .ifEmpty { host }
            if (!onConfirmSas(receiverName, sas)) {
                onProgress(TransferProgress(false, "SEND", "", 0, files.sumOf { it.first.size }, 0, "전송을 취소했습니다."))
                return false
            }

            val shared = LanCrypto.deriveSharedSecret(ownKeys, peerPub)
            val (s2rKey, r2sKey) =
                LanCrypto.deriveDirectionalKeys(shared, LanCrypto.deriveHkdfSalt(transcript))
            val cipher = LanSessionCipher(sendKey = s2rKey, recvKey = r2sKey, roleSalt = LanCrypto.ROLE_SENDER)

            cipher.use {
                // 3. Encrypted PAIR_REQ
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
                    put("name", ownName)
                    put("totalBytes", grandTotal)
                    put("files", filesArr)
                }
                writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_REQ, pairReq.toString().toByteArray(Charsets.UTF_8))

                // Allow receiver up to 60s to tap Accept/Reject without premature sender
                // timeout, but bound the whole wait so a drip cannot extend it.
                deadlineIn.arm(PAIR_DEADLINE_MS)
                val (respType, _) = readEncrypted(input, cipher)
                deadlineIn.arm(CHUNK_PROGRESS_DEADLINE_MS)
                if (respType != FrameCodec.TYPE_PAIR_ACCEPT) {
                    onProgress(TransferProgress(false, "SEND", "", 0, grandTotal, 0, "상대방이 거절했습니다."))
                    return false
                }

                // 4. Stream each file with resume offset accurately reflected in progress
                var totalSent = 0L
                var lastProgressAtMs = 0L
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
                            // Sending is progress too: the ACK read after a long
                            // upload must not inherit an expired deadline.
                            deadlineIn.arm(CHUNK_PROGRESS_DEADLINE_MS)
                            sentForFile += read
                            totalSent += read
                            // Throttle: a progress event per chunk floods the
                            // notification/UI on fast links for no benefit.
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastProgressAtMs < PROGRESS_THROTTLE_MS) continue
                            lastProgressAtMs = nowMs
                            val elapsedSec = maxOf(0.05, (nowMs - startedAt) / 1000.0)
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
                    val ackJson = JSONObject(String(ackPayload, Charsets.UTF_8))
                    val ok = ackJson.optBoolean("ok", false)
                    if (!ok) {
                        // commit_failed: the receiver verified the bytes but could not save them
                        // (storage full / SAF failure); anything else is a verification failure.
                        val msg = if (ackJson.optString("reason", "") == REASON_COMMIT_FAILED) {
                            "상대 기기에 저장하지 못했어요: ${meta.name}"
                        } else {
                            "검증 실패: ${meta.name}"
                        }
                        onProgress(TransferProgress(false, "SEND", meta.name, totalSent, grandTotal, 0, msg))
                        return false
                    }
                }

                writeEncrypted(out, cipher, FrameCodec.TYPE_SESSION_DONE, "{}".toByteArray(Charsets.UTF_8))
                onProgress(TransferProgress(false, "SEND", "", grandTotal, grandTotal, 0, "전송 완료 (${files.size}개)"))
                true
            }
        }
    }

    internal const val REASON_COMMIT_FAILED = "commit_failed"
    internal const val REASON_SHA_MISMATCH = "sha_mismatch"
    internal const val TAG = "WaveShareTransfer"

    /**
     * Receiver side:
     * - Cross-checks FILE_META against approved PAIR_REQ
     * - Uses SHA-256-scoped `.part` files so same-name different-content files never mix
     * - Rejects chunks overflowing declared size
     * - Verifies SHA-256 before calling [onCommitFile] (which supports both File & SAF treeUri!)
     * - Persists `.part.meta` periodically while receiving ([partMetaIntervalBytes]) so a
     *   process kill mid-transfer still resumes from the verified prefix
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
        onFileCommitted: (file: File, fellBack: Boolean, peerName: String) -> Unit = { _, _, _ -> },
        onProgress: (TransferProgress) -> Unit = {},
        /**
         * Cross-session storage reservation: called with the declared total before the
         * pair prompt; returning false rejects before prompting. [onReleaseStorage] is
         * called exactly once when the session ends after a successful reserve.
         */
        onReserveStorage: (totalBytes: Long) -> Boolean = { true },
        onReleaseStorage: (totalBytes: Long) -> Unit = {},
        /** How many newly received bytes between `.part.meta` writes (tests use a tiny value). */
        partMetaIntervalBytes: Long = PART_META_INTERVAL_BYTES
    ): Boolean {
        val ownName = ownNameField(receiverName)
        if (!stagingDir.exists()) stagingDir.mkdirs()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.soTimeout = TRANSFER_IO_TIMEOUT_MS

        // Drop abandoned .part files from long-dead sessions (never ones a live
        // session has claimed) so interrupted receives do not accumulate forever.
        runCatching {
            PartCleanup.cleanupStaleParts(stagingDir, System.currentTimeMillis(), protectedPaths = claimedPartFiles)
        }
        return socket.use { s ->
            val deadlineIn = DeadlineInputStream(s, s.getInputStream())
            val input = DataInputStream(BufferedInputStream(deadlineIn))
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            deadlineIn.arm(HANDSHAKE_DEADLINE_MS)

            // 1. Handshake v3, commit phase: the sender's commitment + name arrive
            // first; we answer with our own commitment before seeing its key.
            val peerCommitHello = readHello(input)
            val peerCommit = decodeFixedField(peerCommitHello, "commit", LanCrypto.COMMITMENT_BYTES)
            val peerName = peerNameField(peerCommitHello)

            val ownKeys = LanCrypto.generateEcKeyPair()
            val ownNonce = ByteArray(LanCrypto.NONCE_BYTES).also { SecureRandom().nextBytes(it) }
            writeHello(out, JSONObject().apply {
                put("v", LanCrypto.HANDSHAKE_VERSION)
                put(
                    "commit",
                    encodeB64(LanCrypto.commitment(LanCrypto.ROLE_RECEIVER, ownKeys.public.encoded, ownNonce))
                )
                put("name", ownName)
            })

            // 2. Reveal phase: verify the sender's reveal against its commitment
            // before revealing our own key+nonce; a mismatch aborts the session.
            val peerReveal = readHello(input)
            val peerPubBytes = decodeB64(peerReveal.getString("pub"))
            val peerNonce = decodeFixedField(peerReveal, "nonce", LanCrypto.NONCE_BYTES)
            val peerPub = LanCrypto.decodePublicKey(peerPubBytes)
            require(
                LanCrypto.verifyCommitment(peerCommit, LanCrypto.ROLE_SENDER, peerPubBytes, peerNonce)
            ) { "Sender key commitment mismatch; aborting handshake" }
            writeHello(out, JSONObject().apply {
                put("v", LanCrypto.HANDSHAKE_VERSION)
                put("pub", encodeB64(ownKeys.public.encoded))
                put("nonce", encodeB64(ownNonce))
            })

            val transcript = LanCrypto.buildTranscript(
                senderName = peerName,
                receiverName = ownName,
                senderPublicKeyEncoded = peerPubBytes,
                senderNonce = peerNonce,
                receiverPublicKeyEncoded = ownKeys.public.encoded,
                receiverNonce = ownNonce
            )
            val sas = LanCrypto.deriveSasCode(transcript)
            val shared = LanCrypto.deriveSharedSecret(ownKeys, peerPub)
            val (s2rKey, r2sKey) =
                LanCrypto.deriveDirectionalKeys(shared, LanCrypto.deriveHkdfSalt(transcript))
            val cipher = LanSessionCipher(sendKey = r2sKey, recvKey = s2rKey, roleSalt = LanCrypto.ROLE_RECEIVER)
            var reservedTotal = -1L
            try {
            cipher.use {
                // 3. Decrypt PAIR_REQ and validate metadata bounds. The sender may still be
                // looking at its SAS confirm dialog, so allow the pair-wait window here too
                // instead of the shorter transfer IO timeout.
                deadlineIn.arm(PAIR_DEADLINE_MS)
                val (reqType, reqPayload) = readEncrypted(input, cipher)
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
                    require(isValidSha256(o.getString("sha256"))) {
                        "Invalid sha256 format for ${o.optString("name")}"
                    }
                    computedTotal += size
                    require(computedTotal <= MAX_TOTAL_BYTES) {
                        "Declared total exceeds cap: $computedTotal"
                    }
                    approvedFiles.add(
                        FileItemMeta(
                            name = FrameCodec.sanitizeFileName(o.getString("name")),
                            size = size,
                            sha256 = o.getString("sha256").lowercase(),
                            mimeType = sanitizeMimeType(o.optString("mime", "application/octet-stream"))
                        )
                    )
                }

                // The name shown to the user must be the one bound into the SAS
                // transcript during the handshake, not a different PAIR_REQ claim.
                require(reqJson.optString("name", "") == peerName) {
                    "PAIR_REQ name does not match handshake name"
                }
                // Peer-controlled text shown in a dialog/notification: one line, capped.
                val rawSenderName = peerName
                    .replace(Regex("[\\x00-\\x1F\\x7F]"), " ")
                    .trim()
                    .take(48)
                val incoming = IncomingPairRequest(
                    senderName = rawSenderName.ifEmpty { "Android" },
                    sasCode = sas,
                    files = approvedFiles,
                    totalBytes = computedTotal,
                    senderAddress = s.inetAddress?.hostAddress ?: ""
                )

                if (!onReserveStorage(computedTotal)) {
                    writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_REJECT, "{}".toByteArray(Charsets.UTF_8))
                    return false
                }
                reservedTotal = computedTotal
                val accepted = onPairRequest(incoming)
                if (!accepted) {
                    writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_REJECT, "{}".toByteArray(Charsets.UTF_8))
                    return false
                }
                writeEncrypted(out, cipher, FrameCodec.TYPE_PAIR_ACCEPT, "{}".toByteArray(Charsets.UTF_8))
                // Chunk-progress deadline starts now, after the prompt wait.
                deadlineIn.arm(CHUNK_PROGRESS_DEADLINE_MS)

                // 4. Receive each file strictly matching approved PAIR_REQ entry
                var totalReceived = 0L
                val startedAt = System.currentTimeMillis()
                var claimedPart: File? = null
                try {
                for (expectedMeta in approvedFiles) {
                    deadlineIn.arm(CHUNK_PROGRESS_DEADLINE_MS)
                    val (metaType, metaPayload) = readEncrypted(input, cipher)
                    require(metaType == FrameCodec.TYPE_FILE_META) { "Expected FILE_META" }
                    val metaJson = JSONObject(String(metaPayload, Charsets.UTF_8))
                    val safeName = FrameCodec.sanitizeFileName(metaJson.getString("name"))
                    val fileSize = metaJson.getLong("size")
                    val expectedSha = metaJson.getString("sha256").lowercase()

                    require(safeName == expectedMeta.name && fileSize == expectedMeta.size && expectedSha == expectedMeta.sha256) {
                        "FILE_META does not match approved PAIR_REQ entry"
                    }

                    val canonicalPart = File(stagingDir, partFileName(safeName, expectedSha))
                    // Claim the canonical (resumable) `.part`; a concurrent session
                    // receiving the same file stages into its own unique `.part`
                    // (no resume for that duplicate, but no corruption either).
                    val partFile = if (claimPartFile(canonicalPart)) {
                        claimedPart = canonicalPart
                        canonicalPart
                    } else {
                        File(
                            stagingDir,
                            partFileName(safeName, expectedSha)
                                .removeSuffix(".part") +
                                "." + java.util.UUID.randomUUID() + ".part"
                        )
                    }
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
                            val resumeLen = validResumePrefixLen(partFile, expectedSha)
                            if (resumeLen != null) {
                                resumeLen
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
                    // One running SHA-256 covers the whole file: the already staged prefix (when
                    // resuming) plus every chunk as it is written. It lets us snapshot a prefix
                    // hash for `.part.meta` every [partMetaIntervalBytes] without re-reading
                    // the file, and gives the final verification hash without a second pass.
                    val digest = MessageDigest.getInstance("SHA-256")
                    if (resumeOffset > 0L) {
                        FileInputStream(partFile).use { fis ->
                            val buf = ByteArray(64 * 1024)
                            var remaining = resumeOffset
                            while (remaining > 0L) {
                                val read = fis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (read <= 0) break
                                digest.update(buf, 0, read)
                                remaining -= read
                            }
                            check(remaining == 0L) { "Staged prefix shorter than resume offset" }
                        }
                    }
                    var metaSavedAtBytes = resumeOffset
                    var emptyChunks = 0
                    var lastProgressAtMs = 0L
                    try {
                        FileOutputStream(partFile, resumeOffset > 0L).use { fos ->
                            while (fileBytes < fileSize) {
                                val (chunkType, chunk) = readEncrypted(input, cipher)
                                require(chunkType == FrameCodec.TYPE_FILE_CHUNK) { "Expected FILE_CHUNK" }
                                val remaining = fileSize - fileBytes
                                require(chunk.size.toLong() <= remaining) {
                                    "Received chunk exceeds declared file size ($fileSize)"
                                }
                                if (chunk.isEmpty()) {
                                    // Empty chunks make no progress: cap them and do
                                    // not let them extend the progress deadline.
                                    require(++emptyChunks <= MAX_EMPTY_CHUNKS) {
                                        "Too many empty chunks"
                                    }
                                    continue
                                }
                                emptyChunks = 0
                                deadlineIn.arm(CHUNK_PROGRESS_DEADLINE_MS)
                                fos.write(chunk)
                                fileBytes += chunk.size
                                totalReceived += chunk.size
                                digest.update(chunk)
                                if (partMetaIntervalBytes > 0L && fileBytes - metaSavedAtBytes >= partMetaIntervalBytes) {
                                    // Hard-kill insurance: the OS can kill the process at any moment,
                                    // and a .meta written only in the catch block would never exist.
                                    val prefixSha = digestSnapshotHex(digest)
                                        ?: FileInputStream(partFile).use { computeSha256(it) }
                                    writePartMeta(partFile, expectedSha, fileBytes, prefixSha)
                                    metaSavedAtBytes = fileBytes
                                }
                                val nowMs = System.currentTimeMillis()
                                if (nowMs - lastProgressAtMs < PROGRESS_THROTTLE_MS &&
                                    fileBytes < fileSize
                                ) continue
                                lastProgressAtMs = nowMs
                                val elapsedSec = maxOf(0.05, (nowMs - startedAt) / 1000.0)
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
                                val prefixLen = partFile.length()
                                val prefixSha = if (prefixLen == fileBytes) {
                                    digestSnapshotHex(digest) ?: FileInputStream(partFile).use { computeSha256(it) }
                                } else {
                                    // A partly written chunk: the digest no longer matches the file.
                                    FileInputStream(partFile).use { computeSha256(it) }
                                }
                                writePartMeta(partFile, expectedSha, prefixLen, prefixSha)
                            }
                        }
                        throw e
                    }

                    val actualSha = if (fileBytes == fileSize) {
                        digestSnapshotHex(digest) ?: FileInputStream(partFile).use { computeSha256(it) }
                    } else {
                        FileInputStream(partFile).use { computeSha256(it) }
                    }
                    val ok = actualSha.equals(expectedSha, ignoreCase = true)
                    if (!ok) {
                        cleanupPartAndMeta(partFile)
                        writeEncrypted(
                            out,
                            cipher,
                            FrameCodec.TYPE_FILE_ACK,
                            JSONObject().put("ok", false).put("sha256", actualSha)
                                .put("reason", REASON_SHA_MISMATCH).toString().toByteArray(Charsets.UTF_8)
                        )
                        onProgress(
                            TransferProgress(false, "RECV", safeName, totalReceived, computedTotal, 0, "검증에 실패했어요: $safeName")
                        )
                        return false
                    }

                    val fellBack = try {
                        onCommitFile(partFile, safeName, expectedMeta.mimeType)
                    } catch (e: Exception) {
                        // The bytes verified but could not be saved (storage full, SAF provider
                        // error, ...). Answer FILE_ACK(ok=false) right away so the sender fails
                        // immediately instead of waiting out its 30s IO timeout; the verified
                        // .part stays staged so a retry can commit it without re-uploading.
                        transferLogWarn(TAG, "Commit failed for $safeName: ${e.message}", e)
                        runCatching {
                            writeEncrypted(
                                out,
                                cipher,
                                FrameCodec.TYPE_FILE_ACK,
                                JSONObject().put("ok", false).put("sha256", actualSha)
                                    .put("reason", REASON_COMMIT_FAILED).toString().toByteArray(Charsets.UTF_8)
                            )
                        }
                        onProgress(
                            TransferProgress(false, "RECV", safeName, totalReceived, computedTotal, 0, "저장하지 못했어요: $safeName")
                        )
                        throw e
                    }
                    runCatching { partMetaFile(partFile).delete() }
                    onFileCommitted(partFile, fellBack, rawSenderName)
                    writeEncrypted(
                        out,
                        cipher,
                        FrameCodec.TYPE_FILE_ACK,
                        JSONObject().put("ok", true).put("sha256", actualSha).toString().toByteArray(Charsets.UTF_8)
                    )
                    claimedPart?.let { releasePartFile(it) }
                    claimedPart = null
                }
                } finally {
                    claimedPart?.let { releasePartFile(it) }
                }

                runCatching { readEncrypted(input, cipher) }
                onProgress(TransferProgress(false, "RECV", "", computedTotal, computedTotal, 0, "수신 완료 (${approvedFiles.size}개)"))
                true
            }
            } finally {
                if (reservedTotal >= 0L) onReleaseStorage(reservedTotal)
            }
        }
    }

    /**
     * Atomically reserves the destination name (creating an empty placeholder) so
     * concurrent commits of the same name cannot both pick it and overwrite each
     * other. Throws when every candidate up to (998) is taken instead of returning
     * an existing file to clobber; the commit caller reports that as a save failure
     * and the verified `.part` stays staged.
     */
    internal fun uniqueFile(dir: File, safeName: String): File =
        com.waveshare.app.util.LocalCopyGuard.reserveUniqueFile(dir, safeName)
            ?: throw IllegalStateException("No free destination name for $safeName")
}

class TransferServer(
    private val port: Int,
    private val receiverNameProvider: () -> String,
    private val stagingDirProvider: () -> File,
    private val onPairRequest: (IncomingPairRequest) -> Boolean,
    private val onCommitFile: (stagedFile: File, safeName: String, mimeType: String) -> Boolean,
    private val onFileCommitted: (file: File, fellBack: Boolean, peerName: String) -> Unit,
    private val onProgress: (TransferProgress) -> Unit,
    private val maxConcurrent: Int = 4,
    /** Bind/accept failures the user should hear about (e.g. the port is already taken). */
    private val onError: (Throwable) -> Unit = {},
    /**
     * A receive session died with an exception (dropped Wi-Fi, storage error, commit failure).
     * Never called for a session cut short by [stop]: that is a normal shutdown.
     */
    private val onSessionError: (Throwable) -> Unit = {},
    /** Cross-session storage reservation, forwarded to each receive session. */
    private val onReserveStorage: (totalBytes: Long) -> Boolean = { true },
    private val onReleaseStorage: (totalBytes: Long) -> Unit = {}
) {
    // Per-IP admission: caps concurrent connections and handshake attempts per
    // minute, so one peer cannot hold all slots or grind SAS codes online.
    private val rateLimiter = IpRateLimiter()
    @Volatile private var running = false
    @Volatile private var serverSocket: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(maxConcurrent)
    private val slots = Semaphore(maxConcurrent)
    private val activeSessions = AtomicInteger(0)

    /**
     * Receive sessions being handled right now. With concurrent senders finishing out of
     * order, the service must not treat one "inactive" progress event as "everything is done"
     * (that used to clear the live progress and even stop the service under another session).
     */
    val activeSessionCount: Int get() = activeSessions.get()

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
                if (!running) {
                    // stop() closed the listening socket right as a client arrived: drop it
                    // quietly (the pool is shutting down, so there is nothing to hand it to).
                    runCatching { client.close() }
                    break
                }
                val clientIp = client.inetAddress?.hostAddress ?: ""
                if (!rateLimiter.tryAcquire(clientIp, System.currentTimeMillis())) {
                    runCatching { client.close() }
                    continue
                }
                if (!slots.tryAcquire()) {
                    // Reject excess spam connections immediately without stalling accept().
                    rateLimiter.release(clientIp)
                    runCatching { client.close() }
                    continue
                }
                clients.add(client)
                activeSessions.incrementAndGet()
                try {
                    pool.execute { handleClient(client, clientIp) }
                } catch (e: RejectedExecutionException) {
                    rateLimiter.release(clientIp)
                    // stop() shut the pool down between accept() and execute(): a normal
                    // shutdown race, not a receive failure (no error callback, no stuck count).
                    activeSessions.decrementAndGet()
                    clients.remove(client)
                    slots.release()
                    runCatching { client.close() }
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

    /**
     * One accepted connection on a pool thread. Whatever happens (success, rejection, network
     * drop, commit failure), the active-session count goes down. A terminal (inactive)
     * progress event is delivered only when this was the LAST running session: while another
     * session is still active, the live progress belongs to it (it emits its own terminal
     * event when it ends), and when a session dies with an exception without any final event
     * a failure event is synthesized so the notification/UI never stay stuck on "수신 중".
     */
    private fun handleClient(client: Socket, clientIp: String) {
        var failure: Throwable? = null
        var terminal: TransferProgress? = null
        try {
            TransferProtocol.handleIncomingConnection(
                socket = client,
                receiverName = receiverNameProvider(),
                stagingDir = stagingDirProvider(),
                onPairRequest = onPairRequest,
                onCommitFile = onCommitFile,
                onFileCommitted = onFileCommitted,
                onReserveStorage = onReserveStorage,
                onReleaseStorage = onReleaseStorage,
                onProgress = { progress ->
                    if (progress.active) {
                        onProgress(progress)
                    } else {
                        // Hold it until the counter is decremented: the service must see a
                        // terminal event only once the LAST session has finished.
                        terminal = progress
                    }
                }
            )
        } catch (e: Exception) {
            failure = e
            runCatching { client.close() }
            if (running) {
                // stop() closes sockets under parked handlers: only a failure while the
                // server is still accepting is a real receive error worth reporting.
                transferLogWarn(TransferProtocol.TAG, "Receive session failed: ${e.message}", e)
                onSessionError(e)
            }
        } finally {
            clients.remove(client)
            rateLimiter.release(clientIp)
            slots.release()
            val remaining = activeSessions.decrementAndGet()
            if (remaining <= 0 && running) {
                val last = terminal ?: if (failure != null) {
                    TransferProgress(
                        false, "RECV", "", 0, 0, 0,
                        "수신을 마치지 못했어요 · 연결이 끊어졌거나 저장하지 못했어요"
                    )
                } else {
                    null // clean rejection/timeout: nothing was ever active for this session
                }
                if (last != null) onProgress(last)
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
