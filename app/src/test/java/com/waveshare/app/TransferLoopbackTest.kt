package com.waveshare.app

import com.waveshare.app.transfer.FileItemMeta
import com.waveshare.app.transfer.TransferProtocol
import com.waveshare.app.transfer.TransferServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

class TransferLoopbackTest {

    @Test
    fun encryptedLoopbackTransferCommitsVerifiedFile() {
        val tempDir = Files.createTempDirectory("waveshare-test-").toFile()
        val payload = ByteArray(150_000) { i -> ((i * 31) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "sample_ep01.mp3", size = payload.size.toLong(), sha256 = sha)

        val senderSas = AtomicReference("")
        val receiverSas = AtomicReference("")
        val committed = AtomicReference<File?>(null)

        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                val client = ss.accept()
                TransferProtocol.handleIncomingConnection(
                    socket = client,
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { req ->
                        receiverSas.set(req.sasCode)
                        true
                    },
                    onCommitFile = { staged, safeName, _ ->
                        val dest = File(tempDir, safeName)
                        assertTrue(staged.renameTo(dest))
                        committed.set(dest)
                        false
                    }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) }),
            chunkBytes = 32 * 1024,
            onSasReady = { sas -> senderSas.set(sas) }
        )

        val recvOk = recvFuture.get()
        exec.shutdownNow()

        assertTrue(sentOk)
        assertTrue(recvOk)
        assertEquals(6, senderSas.get().length)
        assertEquals(senderSas.get(), receiverSas.get())
        val outFile = committed.get()!!
        assertTrue(outFile.exists())
        assertArrayEquals(payload, outFile.readBytes())
        tempDir.deleteRecursively()
    }

    @Test
    fun resumeFromShaScopedPartFileCompletesIdenticalBytes() {
        val tempDir = Files.createTempDirectory("waveshare-resume-").toFile()
        val payload = ByteArray(100_000) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "episode.mp3", size = payload.size.toLong(), sha256 = sha)

        // Pre-populate first 40,000 bytes in the SHA-scoped .part file WITH matching .part.meta sidecar.
        val prefix = payload.copyOfRange(0, 40_000)
        val partFile = File(tempDir, TransferProtocol.partFileName(meta.name, sha))
        partFile.writeBytes(prefix)
        val prefixSha = TransferProtocol.computeSha256(ByteArrayInputStream(prefix))
        TransferProtocol.partMetaFile(partFile).writeText(
            """{"expectedSha":"$sha","prefixLen":40000,"prefixSha":"$prefixSha"}""",
            Charsets.UTF_8
        )

        // Different-content same-name .part file must NOT collide.
        val otherPart = File(tempDir, TransferProtocol.partFileName(meta.name, "deadbeef00001111"))
        otherPart.writeBytes("corrupt-old".toByteArray())

        val committed = AtomicReference<File?>(null)
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { true },
                    onCommitFile = { staged, safeName, _ ->
                        val dest = File(tempDir, safeName)
                        assertTrue(staged.renameTo(dest))
                        committed.set(dest)
                        false
                    }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) }),
            chunkBytes = 16 * 1024
        )

        assertTrue(sentOk)
        assertTrue(recvFuture.get())
        assertArrayEquals(payload, committed.get()!!.readBytes())
        assertTrue(otherPart.exists()) // untouched
        assertFalse(TransferProtocol.partMetaFile(partFile).exists()) // cleaned after commit
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun corruptedPartialWithoutValidMetaRestartsFromZeroAndSucceeds() {
        val tempDir = Files.createTempDirectory("waveshare-badmeta-").toFile()
        val payload = ByteArray(80_000) { i -> ((i * 29 + 7) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "corrupt_partial.bin", size = payload.size.toLong(), sha256 = sha)

        val partFile = File(tempDir, TransferProtocol.partFileName(meta.name, sha))
        partFile.writeBytes(ByteArray(20_000) { 0x55.toByte() }) // corrupted prefix, no .meta

        val committed = AtomicReference<File?>(null)
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { true },
                    onCommitFile = { staged, safeName, _ ->
                        val dest = File(tempDir, safeName)
                        assertTrue(staged.renameTo(dest))
                        committed.set(dest)
                        false
                    }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) }),
            chunkBytes = 16 * 1024
        )

        assertTrue(sentOk)
        assertTrue(recvFuture.get())
        assertArrayEquals(payload, committed.get()!!.readBytes())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun tamperedSha256RejectsAndDeletesCorruptPart() {
        val tempDir = Files.createTempDirectory("waveshare-tamper-").toFile()
        val payload = ByteArray(20_000) { i -> (i and 0xFF).toByte() }
        val wrongSha = "0".repeat(64)
        val meta = FileItemMeta(name = "bad.bin", size = payload.size.toLong(), sha256 = wrongSha)

        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { true }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) })
        )

        assertFalse(sentOk)
        assertFalse(recvFuture.get())
        assertFalse(File(tempDir, TransferProtocol.partFileName(meta.name, wrongSha)).exists())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun rejectedPairingStopsTransferCleanly() {
        val tempDir = Files.createTempDirectory("waveshare-reject-").toFile()
        val payload = "secret".toByteArray()
        val meta = FileItemMeta(
            name = "test.apk",
            size = payload.size.toLong(),
            sha256 = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        )
        assertTrue(meta.isDangerous)

        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { false }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Stranger",
            files = listOf(meta to { ByteArrayInputStream(payload) })
        )

        assertFalse(sentOk)
        assertFalse(recvFuture.get())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun senderSasGateAbortsBeforePairRequest() {
        val tempDir = Files.createTempDirectory("waveshare-sasgate-").toFile()
        val payload = "hello".toByteArray()
        val meta = FileItemMeta(
            name = "gate.txt",
            size = payload.size.toLong(),
            sha256 = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        )
        val receiverPrompted = AtomicReference(false)
        val confirmName = AtomicReference("")
        val confirmSas = AtomicReference("")

        val serverSocket = ServerSocket(0)
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                runCatching {
                    TransferProtocol.handleIncomingConnection(
                        socket = ss.accept(),
                        receiverName = "Tab A6",
                        stagingDir = tempDir,
                        onPairRequest = {
                            receiverPrompted.set(true)
                            true
                        }
                    )
                }.getOrDefault(false)
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = serverSocket.localPort,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) }),
            onConfirmSas = { receiverName, sas ->
                confirmName.set(receiverName)
                confirmSas.set(sas)
                false // user says the code does not match
            }
        )

        assertFalse(sentOk)
        assertEquals("Tab A6", confirmName.get())
        assertEquals(6, confirmSas.get().length)
        assertFalse("receiver must never be prompted", receiverPrompted.get())
        assertFalse(recvFuture.get())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun serverStopClosesConnectedClients() {
        val tempDir = Files.createTempDirectory("waveshare-stop-").toFile()
        // TransferServer does not expose its bound port, so bind a probe to pick a free
        // port first, then hand that port to the server.
        val probe = ServerSocket(0)
        val port = probe.localPort
        probe.close()
        val bound = TransferServer(
            port = port,
            receiverNameProvider = { "Tab A6" },
            stagingDirProvider = { tempDir },
            onPairRequest = { true },
            onCommitFile = { _, _, _ -> false },
            onFileCommitted = { _, _ -> },
            onProgress = {}
        )
        val exec = Executors.newSingleThreadExecutor()
        val loop = exec.submit { bound.startLoop() }
        Thread.sleep(300)

        val client = Socket("127.0.0.1", port)
        client.soTimeout = 5_000
        Thread.sleep(300) // handler thread is parked reading HELLO

        bound.stop()
        // The server closed our socket: reading gives EOF instead of hanging.
        assertEquals(-1, client.getInputStream().read())
        client.close()
        loop.get()
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun serverBindFailureIsReported() {
        val tempDir = Files.createTempDirectory("waveshare-bind-").toFile()
        val blocker = ServerSocket(0)
        val error = AtomicReference<Throwable?>(null)
        val server = TransferServer(
            port = blocker.localPort,
            receiverNameProvider = { "Tab A6" },
            stagingDirProvider = { tempDir },
            onPairRequest = { true },
            onCommitFile = { _, _, _ -> false },
            onFileCommitted = { _, _ -> },
            onProgress = {},
            onError = { error.set(it) }
        )
        server.startLoop() // bind fails: must report and return, not throw or hang
        assertTrue(error.get() != null)
        blocker.close()
        tempDir.deleteRecursively()
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeB64RejectsInvalidChars() {
        TransferProtocol.decodeB64("!!!!")
    }

    @Test
    fun sanitizeMimeTypeRejectsMalformedValues() {
        assertEquals("audio/mpeg", TransferProtocol.sanitizeMimeType("audio/mpeg"))
        assertEquals("application/octet-stream", TransferProtocol.sanitizeMimeType("bad mime/type; evil"))
        assertEquals("application/octet-stream", TransferProtocol.sanitizeMimeType("../etc"))
        assertEquals("application/octet-stream", TransferProtocol.sanitizeMimeType(null))
    }

    @Test
    fun completedPartFileWithMatchingShaCommitsWithoutReupload() {
        val tempDir = Files.createTempDirectory("waveshare-cached-").toFile()
        val payload = ByteArray(12_000) { i -> ((i * 13) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "already.bin", size = payload.size.toLong(), sha256 = sha)

        val partFile = File(tempDir, TransferProtocol.partFileName(meta.name, sha))
        partFile.writeBytes(payload)

        val committed = AtomicReference<File?>(null)
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { true },
                    onCommitFile = { staged, safeName, _ ->
                        val dest = File(tempDir, safeName)
                        assertTrue(staged.renameTo(dest))
                        committed.set(dest)
                        false
                    }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) })
        )

        assertTrue(sentOk)
        assertTrue(recvFuture.get())
        assertArrayEquals(payload, committed.get()!!.readBytes())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun commitFallbackIsReportedForThatFile() {
        val tempDir = Files.createTempDirectory("waveshare-fallback-").toFile()
        val payload = ByteArray(10_000) { i -> ((i * 17) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "fallback.bin", size = payload.size.toLong(), sha256 = sha)

        // The commit reports a fallback for this file; the completion callback must
        // receive that same per-file flag, not a service-wide one another receive set.
        val committedFellBack = AtomicReference<Boolean?>(null)
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { true },
                    onCommitFile = { staged, safeName, _ ->
                        assertTrue(staged.renameTo(File(tempDir, safeName)))
                        true
                    },
                    onFileCommitted = { _, fellBack -> committedFellBack.set(fellBack) }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) })
        )

        assertTrue(sentOk)
        assertTrue(recvFuture.get())
        assertEquals(true, committedFellBack.get())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun computeSha256AndSizeCountsExactBytes() {
        val payload = ByteArray(150 * 1024) { (it % 251).toByte() }
        val (sha, size) = TransferProtocol.computeSha256AndSize(ByteArrayInputStream(payload))
        assertEquals(payload.size.toLong(), size)
        assertEquals(TransferProtocol.computeSha256(ByteArrayInputStream(payload)), sha)

        val (emptySha, emptySize) = TransferProtocol.computeSha256AndSize(ByteArrayInputStream(ByteArray(0)))
        assertEquals(0L, emptySize)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", emptySha)
    }
}
