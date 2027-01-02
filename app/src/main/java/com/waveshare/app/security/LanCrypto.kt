package com.waveshare.app.security

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Arrays
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * OS-version-independent zero-trust LAN encryption (API 22~35).
 *
 * Uses ECDH P-256 -> HKDF-SHA256 -> AES-256-GCM with per-frame monotonic sequence
 * numbers inside both the 12-byte GCM nonce and AAD to prevent tampering/replay.
 *
 * Handshake v3 ([LanCrypto.HANDSHAKE_VERSION]) is a breaking change from v2: both
 * peers first exchange a commitment H(role ‖ public key ‖ nonce) and only then
 * reveal key+nonce, and the SAS code / HKDF salt are derived from a transcript
 * binding roles, both nonces, both device names and the protocol version. In v2
 * the sender alone chose the salt, so a MITM could grind salts until its SAS
 * matched the real one; v2 peers are rejected outright instead of downgrading.
 */
/**
 * One direction's key per side ([LanCrypto.deriveDirectionalKeys]): even if both
 * peers pick the same role, their send keys differ, so a key+nonce pair is never
 * reused across directions.
 */
class LanSessionCipher(
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    private val roleSalt: Byte
) : AutoCloseable {
    init {
        require(roleSalt == LanCrypto.ROLE_SENDER || roleSalt == LanCrypto.ROLE_RECEIVER) {
            "Invalid roleSalt: $roleSalt"
        }
        require(sendKey.size == 32 && recvKey.size == 32) { "Session keys must be 256-bit" }
        require(!sendKey.contentEquals(recvKey)) { "Directional keys must differ" }
    }

    private val sendSeq = AtomicLong(1L)
    private val lastRecvSeq = AtomicLong(0L)
    private val sendSecret = SecretKeySpec(sendKey, "AES")
    private val recvSecret = SecretKeySpec(recvKey, "AES")
    private val peerRoleSalt: Byte = if (roleSalt == LanCrypto.ROLE_SENDER) LanCrypto.ROLE_RECEIVER else LanCrypto.ROLE_SENDER

    fun encrypt(plaintext: ByteArray, frameType: Byte): EncryptedFrame {
        val seq = sendSeq.getAndIncrement()
        val nonce = buildNonce(roleSalt, seq)
        val aad = buildAad(frameType, seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sendSecret, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedFrame(seq = seq, frameType = frameType, ciphertext = ciphertext)
    }

    @Synchronized
    fun decrypt(frame: EncryptedFrame): ByteArray {
        val prev = lastRecvSeq.get()
        require(frame.seq > prev) { "Replay or out-of-order frame detected: ${frame.seq} <= $prev" }
        val nonce = buildNonce(peerRoleSalt, frame.seq)
        val aad = buildAad(frame.frameType, frame.seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, recvSecret, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(frame.ciphertext)
        lastRecvSeq.set(frame.seq)
        return plain
    }

    override fun close() {
        // SecretKeySpec keeps its own copy; this wipes the caller's arrays, which
        // is the most the JCE API allows.
        Arrays.fill(sendKey, 0.toByte())
        Arrays.fill(recvKey, 0.toByte())
    }

    private fun buildNonce(role: Byte, seq: Long): ByteArray {
        val buf = ByteBuffer.allocate(GCM_NONCE_BYTES)
        buf.put(role)
        buf.put(0)
        buf.put(0)
        buf.put(0)
        buf.putLong(seq)
        return buf.array()
    }

    private fun buildAad(frameType: Byte, seq: Long): ByteArray {
        val buf = ByteBuffer.allocate(9)
        buf.put(frameType)
        buf.putLong(seq)
        return buf.array()
    }

    companion object {
        private const val GCM_TAG_BITS = 128
        private const val GCM_NONCE_BYTES = 12
    }
}

data class EncryptedFrame(
    val seq: Long,
    val frameType: Byte,
    val ciphertext: ByteArray
)

object LanCrypto {
    const val ROLE_SENDER: Byte = 0x01
    const val ROLE_RECEIVER: Byte = 0x02

    /**
     * Pairing handshake version, sent as "v" in every HELLO frame and bound into
     * the transcript. v2 (sender-chosen salt, no commitment) is not accepted:
     * a peer that does not speak exactly this version aborts the handshake.
     * (The frame-level version in FrameCodec is separate and unchanged.)
     */
    const val HANDSHAKE_VERSION = 3

    /** Random nonce each peer commits to before revealing its public key. */
    const val NONCE_BYTES = 32

    /** SHA-256 commitment size. */
    const val COMMITMENT_BYTES = 32

    /** Upper bound on a device name bound into the transcript (UTF-8 bytes). */
    const val MAX_NAME_BYTES = 512

    fun generateEcKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    fun decodePublicKey(encodedX509: ByteArray): PublicKey {
        require(encodedX509.size in 1..512) { "Public key encoding too large" }
        val kf = KeyFactory.getInstance("EC")
        val key = kf.generatePublic(X509EncodedKeySpec(encodedX509))
        val ec = key as? ECPublicKey ?: throw IllegalArgumentException("Not an EC public key")
        require(ec.params.curve.field.fieldSize == 256 && ec.params.cofactor == 1) {
            "Peer public key is not on P-256"
        }
        return key
    }

    fun deriveSharedSecret(ownPrivate: KeyPair, peerPublic: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(ownPrivate.private)
        agreement.doPhase(peerPublic, true)
        return agreement.generateSecret()
    }

    /**
     * Derives a 256-bit AES session key via HKDF-SHA256.
     */
    fun deriveAesKey(sharedSecret: ByteArray, salt: ByteArray, info: ByteArray = "WaveShare-v3".toByteArray()): ByteArray {
        val prk = hmacSha256(salt, sharedSecret)
        val okm = hmacSha256(prk, info + byteArrayOf(0x01))
        Arrays.fill(prk, 0.toByte())
        return okm.copyOf(32)
    }

    /** Directional session keys: (sender-to-receiver, receiver-to-sender). */
    fun deriveDirectionalKeys(sharedSecret: ByteArray, salt: ByteArray): Pair<ByteArray, ByteArray> =
        deriveAesKey(sharedSecret, salt, "WaveShare-v3/sender".toByteArray()) to
            deriveAesKey(sharedSecret, salt, "WaveShare-v3/receiver".toByteArray())

    /**
     * Commitment to this peer's ephemeral key, exchanged before either side
     * reveals anything: SHA-256 over length-prefixed
     * ("WaveShare-v3/commit", role, public key, nonce). Because the peer's
     * nonce is still hidden, a MITM cannot grind its own key/nonce against a
     * target SAS; after the reveal it is bound to the committed values.
     */
    fun commitment(role: Byte, publicKeyEncoded: ByteArray, nonce: ByteArray): ByteArray {
        require(role == ROLE_SENDER || role == ROLE_RECEIVER) { "Invalid role: $role" }
        require(publicKeyEncoded.isNotEmpty()) { "Empty public key" }
        require(nonce.size == NONCE_BYTES) { "Nonce must be $NONCE_BYTES bytes" }
        return sha256(
            lengthPrefixed(
                "WaveShare-v3/commit".toByteArray(Charsets.UTF_8),
                byteArrayOf(role),
                publicKeyEncoded,
                nonce
            )
        )
    }

    /** Constant-time check that a revealed key+nonce matches the earlier commitment. */
    fun verifyCommitment(
        expected: ByteArray,
        role: Byte,
        publicKeyEncoded: ByteArray,
        nonce: ByteArray
    ): Boolean {
        if (expected.size != COMMITMENT_BYTES) return false
        if (role != ROLE_SENDER && role != ROLE_RECEIVER) return false
        if (publicKeyEncoded.isEmpty() || nonce.size != NONCE_BYTES) return false
        return MessageDigest.isEqual(expected, commitment(role, publicKeyEncoded, nonce))
    }

    /**
     * Canonical handshake transcript both peers hash for the SAS code and the
     * HKDF salt. Parties appear in role order (sender, then receiver) -- never
     * sorted -- and every field is length-prefixed, so no field boundary can be
     * shifted to make two different handshakes collide. Names are bound as the
     * exact UTF-8 each side sent/announced.
     */
    fun buildTranscript(
        senderName: String,
        receiverName: String,
        senderPublicKeyEncoded: ByteArray,
        senderNonce: ByteArray,
        receiverPublicKeyEncoded: ByteArray,
        receiverNonce: ByteArray,
        version: Int = HANDSHAKE_VERSION
    ): ByteArray {
        val senderNameBytes = senderName.toByteArray(Charsets.UTF_8)
        val receiverNameBytes = receiverName.toByteArray(Charsets.UTF_8)
        require(senderNameBytes.size <= MAX_NAME_BYTES) { "Sender name too long" }
        require(receiverNameBytes.size <= MAX_NAME_BYTES) { "Receiver name too long" }
        require(senderNonce.size == NONCE_BYTES && receiverNonce.size == NONCE_BYTES) {
            "Nonces must be $NONCE_BYTES bytes"
        }
        require(senderPublicKeyEncoded.isNotEmpty() && receiverPublicKeyEncoded.isNotEmpty()) {
            "Empty public key"
        }
        return lengthPrefixed(
            "WaveShare-v3/transcript".toByteArray(Charsets.UTF_8),
            ByteBuffer.allocate(4).putInt(version).array(),
            byteArrayOf(ROLE_SENDER),
            senderNameBytes,
            senderPublicKeyEncoded,
            senderNonce,
            byteArrayOf(ROLE_RECEIVER),
            receiverNameBytes,
            receiverPublicKeyEncoded,
            receiverNonce
        )
    }

    /**
     * Human-verifiable 6-digit SAS code for a [buildTranscript] transcript.
     * Domain-separated from the HKDF salt so the displayed code leaks nothing
     * about the session keys.
     */
    fun deriveSasCode(transcript: ByteArray): String {
        val hash = sha256(
            lengthPrefixed("WaveShare-v3/sas".toByteArray(Charsets.UTF_8), transcript)
        )
        val num = ByteBuffer.wrap(hash, 0, 8).long
        val code = ((num % 1_000_000L) + 1_000_000L) % 1_000_000L
        return code.toString().padStart(6, '0')
    }

    /** HKDF salt for the session keys, bound to the whole handshake transcript. */
    fun deriveHkdfSalt(transcript: ByteArray): ByteArray =
        sha256(lengthPrefixed("WaveShare-v3/hkdf-salt".toByteArray(Charsets.UTF_8), transcript))

    fun sha256Hex(bytes: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        return hash.joinToString("") { "%02x".format(it) }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /** Each field as [4-byte big-endian length][bytes], concatenated. */
    private fun lengthPrefixed(vararg fields: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(fields.sumOf { 4 + it.size })
        for (field in fields) {
            buf.putInt(field.size)
            buf.put(field)
        }
        return buf.array()
    }
}
