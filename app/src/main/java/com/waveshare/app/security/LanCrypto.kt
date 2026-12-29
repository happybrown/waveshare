package com.waveshare.app.security

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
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
 */
class LanSessionCipher(
    private val key: ByteArray,
    private val roleSalt: Byte
) : AutoCloseable {
    private val sendSeq = AtomicLong(1L)
    private val lastRecvSeq = AtomicLong(0L)
    private val secretKey = SecretKeySpec(key, "AES")

    fun encrypt(plaintext: ByteArray, frameType: Byte): EncryptedFrame {
        val seq = sendSeq.getAndIncrement()
        val nonce = buildNonce(roleSalt, seq)
        val aad = buildAad(frameType, seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plaintext)
        return EncryptedFrame(seq = seq, frameType = frameType, ciphertext = ciphertext)
    }

    fun decrypt(frame: EncryptedFrame, peerRoleSalt: Byte): ByteArray {
        val prev = lastRecvSeq.get()
        require(frame.seq > prev) { "Replay or out-of-order frame detected: ${frame.seq} <= $prev" }
        val nonce = buildNonce(peerRoleSalt, frame.seq)
        val aad = buildAad(frame.frameType, frame.seq)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(frame.ciphertext)
        lastRecvSeq.set(frame.seq)
        return plain
    }

    override fun close() {
        Arrays.fill(key, 0.toByte())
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

    fun generateEcKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    fun decodePublicKey(encodedX509: ByteArray): PublicKey {
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePublic(X509EncodedKeySpec(encodedX509))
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
    fun deriveAesKey(sharedSecret: ByteArray, salt: ByteArray, info: ByteArray = "WaveShare-v2".toByteArray()): ByteArray {
        val prk = hmacSha256(salt, sharedSecret)
        val okm = hmacSha256(prk, info + byteArrayOf(0x01))
        Arrays.fill(prk, 0.toByte())
        return okm.copyOf(32)
    }

    /**
     * Derives a human-verifiable 6-digit SAS code matching on both screens.
     */
    fun deriveSasCode(pubA: ByteArray, pubB: ByteArray): String {
        val first = if (compareUnsigned(pubA, pubB) <= 0) pubA else pubB
        val second = if (first === pubA) pubB else pubA
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(first)
        digest.update(second)
        val hash = digest.digest()
        val num = ByteBuffer.wrap(hash, 0, 4).int and 0x7FFFFFFF
        return (num % 1_000_000).toString().padStart(6, '0')
    }

    fun sha256Hex(bytes: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        return hash.joinToString("") { "%02x".format(it) }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }
}
