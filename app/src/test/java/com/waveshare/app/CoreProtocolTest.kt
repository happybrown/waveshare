package com.waveshare.app

import com.waveshare.app.protocol.FrameCodec
import com.waveshare.app.security.LanCrypto
import com.waveshare.app.security.LanSessionCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class CoreProtocolTest {

    @Test
    fun ecdhAesGcmRoundTripAndMatchingSas() {
        val alice = LanCrypto.generateEcKeyPair()
        val bob = LanCrypto.generateEcKeyPair()

        val sasAlice = LanCrypto.deriveSasCode(alice.public.encoded, bob.public.encoded)
        val sasBob = LanCrypto.deriveSasCode(bob.public.encoded, alice.public.encoded)
        assertEquals(6, sasAlice.length)
        assertEquals(sasAlice, sasBob)

        val secretA = LanCrypto.deriveSharedSecret(alice, bob.public)
        val secretB = LanCrypto.deriveSharedSecret(bob, alice.public)
        assertArrayEquals(secretA, secretB)

        val salt = "test-session-salt".toByteArray()
        val (aSend, aRecv) = LanCrypto.deriveDirectionalKeys(secretA, salt)
        val (bSend, bRecv) = LanCrypto.deriveDirectionalKeys(secretB, salt)
        val sender = LanSessionCipher(aSend, aRecv, LanCrypto.ROLE_SENDER)
        val receiver = LanSessionCipher(bRecv, bSend, LanCrypto.ROLE_RECEIVER)

        val msg = "사이렌이 멈출 때까지 - 테스트 페이로드".toByteArray(Charsets.UTF_8)
        val encrypted = sender.encrypt(msg, FrameCodec.TYPE_FILE_CHUNK)
        val decrypted = receiver.decrypt(encrypted)
        assertArrayEquals(msg, decrypted)

        sender.close()
        receiver.close()
    }

    @Test(expected = IllegalArgumentException::class)
    fun replayFrameRejected() {
        val alice = LanCrypto.generateEcKeyPair()
        val bob = LanCrypto.generateEcKeyPair()
        val salt = "replay-salt".toByteArray()
        val (send, recv) = LanCrypto.deriveDirectionalKeys(
            LanCrypto.deriveSharedSecret(alice, bob.public), salt
        )
        val sender = LanSessionCipher(send.copyOf(), recv.copyOf(), LanCrypto.ROLE_SENDER)
        val receiver = LanSessionCipher(recv.copyOf(), send.copyOf(), LanCrypto.ROLE_RECEIVER)

        val f1 = sender.encrypt("hello".toByteArray(), FrameCodec.TYPE_TEXT_SHARE)
        receiver.decrypt(f1)
        receiver.decrypt(f1) // must throw
    }

    @Test(expected = Exception::class)
    fun tamperedCiphertextRejected() {
        val alice = LanCrypto.generateEcKeyPair()
        val bob = LanCrypto.generateEcKeyPair()
        val (send, recv) = LanCrypto.deriveDirectionalKeys(
            LanCrypto.deriveSharedSecret(alice, bob.public), "tamper-salt".toByteArray()
        )
        val sender = LanSessionCipher(send.copyOf(), recv.copyOf(), LanCrypto.ROLE_SENDER)
        val receiver = LanSessionCipher(recv.copyOf(), send.copyOf(), LanCrypto.ROLE_RECEIVER)
        val frame = sender.encrypt("hello".toByteArray(), FrameCodec.TYPE_TEXT_SHARE)
        frame.ciphertext[0] = (frame.ciphertext[0].toInt() xor 1).toByte()
        receiver.decrypt(frame) // GCM tag must reject
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidRoleRejected() {
        LanSessionCipher(ByteArray(32) { 1 }, ByteArray(32) { 2 }, 0x7F)
    }

    @Test
    fun frameCodecAndSanitizer() {
        val buf = ByteArrayOutputStream()
        val payload = "hello-waveshare".toByteArray()
        FrameCodec.writeFrame(DataOutputStream(buf), FrameCodec.TYPE_PAIR_REQ, 7L, payload)
        val parsed = FrameCodec.readFrame(DataInputStream(ByteArrayInputStream(buf.toByteArray())))
        assertEquals(FrameCodec.TYPE_PAIR_REQ, parsed.type)
        assertEquals(7L, parsed.seq)
        assertArrayEquals(payload, parsed.payload)

        assertEquals("passwd", FrameCodec.sanitizeFileName("../../etc/passwd"))
        assertEquals("file.mp3apk", FrameCodec.sanitizeFileName("file.mp3\u202Eapk"))
        assertEquals("hidden.txt", FrameCodec.sanitizeFileName("...hidden.txt"))
        assertTrue(FrameCodec.isPotentiallyDangerousFile("app-release.apk"))
        assertFalse(FrameCodec.isPotentiallyDangerousFile("episode01.mp3"))
    }

    @Test
    fun sanitizeTruncatesByUtf8BytesKeepingExtension() {
        // 180 Korean characters are 540 UTF-8 bytes: a character cap would blow the
        // 255-byte filesystem name limit (and the receiver's .part wrapping on top).
        val korean = "가".repeat(180) + ".mp3"
        val cleaned = FrameCodec.sanitizeFileName(korean)
        assertTrue(cleaned.endsWith(".mp3"))
        assertTrue(
            "name is ${cleaned.toByteArray(Charsets.UTF_8).size} bytes",
            cleaned.toByteArray(Charsets.UTF_8).size <= FrameCodec.MAX_NAME_BYTES
        )
        // No split multi-byte character at the cut: re-encoding round-trips cleanly.
        assertEquals(cleaned, String(cleaned.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertFalse(cleaned.contains('\uFFFD'))

        // Surrogate pairs (4-byte emoji) are never split either.
        val emoji = "🐶".repeat(100) + ".png"
        val cleanedEmoji = FrameCodec.sanitizeFileName(emoji)
        assertTrue(cleanedEmoji.endsWith(".png"))
        assertTrue(cleanedEmoji.toByteArray(Charsets.UTF_8).size <= FrameCodec.MAX_NAME_BYTES)
        assertEquals(cleanedEmoji, String(cleanedEmoji.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test
    fun sanitizeStripsTrailingDotsAndRemainingBidiControls() {
        assertEquals("file.txt", FrameCodec.sanitizeFileName("file.txt..."))
        assertEquals("file.txt", FrameCodec.sanitizeFileName("file.txt. . "))
        // U+061C ARABIC LETTER MARK and U+2060 WORD JOINER also disguise extensions.
        assertEquals("file.mp3apk", FrameCodec.sanitizeFileName("file.mp3\u061Capk"))
        assertEquals("file.mp3apk", FrameCodec.sanitizeFileName("file.mp3\u2060apk"))
        // A name of nothing but dots falls back instead of returning an empty/hidden name.
        assertTrue(FrameCodec.sanitizeFileName("...").startsWith("file_"))
        // Leading dots and spaces go together: no stray leading space left behind.
        assertEquals("foo.txt", FrameCodec.sanitizeFileName(".. foo.txt"))
        assertEquals("foo.txt", FrameCodec.sanitizeFileName(". . foo.txt"))
    }
}
