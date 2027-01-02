package com.waveshare.app

import com.waveshare.app.protocol.FrameCodec
import com.waveshare.app.security.LanCrypto
import com.waveshare.app.transfer.FileItemMeta
import com.waveshare.app.transfer.TransferProgress
import com.waveshare.app.transfer.TransferProtocol
import com.waveshare.app.transfer.TransferServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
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
            onFileCommitted = { _, _, _ -> },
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
            onFileCommitted = { _, _, _ -> },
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
                    onFileCommitted = { _, fellBack, _ -> committedFellBack.set(fellBack) }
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

    /** Polls [condition] until it holds or [timeoutMs] elapses; fails the test on timeout. */
    private fun waitFor(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("Timed out waiting for: $what", condition())
    }

    @Test
    fun commitExceptionAnswersAckFailureSoTheSenderFailsFast() {
        val tempDir = Files.createTempDirectory("waveshare-commitfail-").toFile()
        val payload = ByteArray(40_000) { i -> ((i * 7 + 1) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "keep.bin", size = payload.size.toLong(), sha256 = sha)

        val serverSocket = ServerSocket(0)
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                runCatching {
                    TransferProtocol.handleIncomingConnection(
                        socket = ss.accept(),
                        receiverName = "Tab A6",
                        stagingDir = tempDir,
                        onPairRequest = { true },
                        onCommitFile = { _, _, _ -> throw IllegalStateException("disk full") }
                    )
                }.getOrDefault(false)
            }
        }

        val lastProgress = AtomicReference<TransferProgress?>(null)
        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = serverSocket.localPort,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) }),
            onProgress = { p -> lastProgress.set(p) }
        )

        // Without the FILE_ACK(ok=false) reply this call would hang in its 30s IO read timeout.
        assertFalse(sentOk)
        assertFalse(recvFuture.get())
        val finalProgress = lastProgress.get()!!
        assertFalse(finalProgress.active)
        assertTrue(finalProgress.statusText, finalProgress.statusText.contains("저장하지 못했어요"))
        // The verified .part stays staged so a retry can commit it without re-uploading.
        assertTrue(File(tempDir, TransferProtocol.partFileName(meta.name, sha)).exists())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun serverReportsSessionFailureAndClearsActiveStateAfterCommitError() {
        val tempDir = Files.createTempDirectory("waveshare-serverfail-").toFile()
        val payload = ByteArray(30_000) { i -> ((i * 11) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "fail.bin", size = payload.size.toLong(), sha256 = sha)

        val probe = ServerSocket(0)
        val port = probe.localPort
        probe.close()
        val events = CopyOnWriteArrayList<TransferProgress>()
        val sessionErrors = CopyOnWriteArrayList<Throwable>()
        val bindError = AtomicReference<Throwable?>(null)
        val server = TransferServer(
            port = port,
            receiverNameProvider = { "Tab A6" },
            stagingDirProvider = { tempDir },
            onPairRequest = { true },
            onCommitFile = { _, _, _ -> throw IllegalStateException("commit boom") },
            onFileCommitted = { _, _, _ -> },
            onProgress = { p -> events.add(p) },
            onError = { e -> bindError.set(e) },
            onSessionError = { e -> sessionErrors.add(e) }
        )
        val exec = Executors.newSingleThreadExecutor()
        val loop = exec.submit { server.startLoop() }
        Thread.sleep(300)

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) })
        )

        assertFalse(sentOk)
        waitFor("session error reported, count 0 and inactive progress") {
            sessionErrors.isNotEmpty() && server.activeSessionCount == 0 && events.any { !it.active }
        }
        assertNull(bindError.get())
        assertEquals(1, sessionErrors.size)
        val last = events.last()
        assertFalse("a failed session must end with an inactive progress event", last.active)
        assertEquals("fail.bin", last.fileName)
        assertTrue(last.statusText, last.statusText.contains("저장하지 못했어요"))

        server.stop()
        loop.get()
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun droppedConnectionBeforeHandshakeEndsWithInactiveProgress() {
        val tempDir = Files.createTempDirectory("waveshare-drop-").toFile()
        val probe = ServerSocket(0)
        val port = probe.localPort
        probe.close()
        val events = CopyOnWriteArrayList<TransferProgress>()
        val sessionErrors = CopyOnWriteArrayList<Throwable>()
        val server = TransferServer(
            port = port,
            receiverNameProvider = { "Tab A6" },
            stagingDirProvider = { tempDir },
            onPairRequest = { true },
            onCommitFile = { _, _, _ -> false },
            onFileCommitted = { _, _, _ -> },
            onProgress = { p -> events.add(p) },
            onSessionError = { e -> sessionErrors.add(e) }
        )
        val exec = Executors.newSingleThreadExecutor()
        val loop = exec.submit { server.startLoop() }
        Thread.sleep(300)

        // Connect and drop without a HELLO: the handler dies in readFrame (no progress event
        // was ever sent for this session). The server must still report it and emit a terminal
        // inactive event so the notification cannot stay stuck on "수신 중".
        Socket("127.0.0.1", port).close()

        waitFor("dropped session reported and closed out") {
            sessionErrors.isNotEmpty() && server.activeSessionCount == 0 && events.any { !it.active }
        }
        assertEquals(1, sessionErrors.size)
        assertFalse(events.last().active)
        assertTrue(events.last().statusText, events.last().statusText.contains("수신을 마치지 못했어요"))

        server.stop()
        loop.get()
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun periodicPartMetaLeavesAResumablePrefixAfterAHardKill() {
        val tempDir = Files.createTempDirectory("waveshare-hardkill-").toFile()
        val payload = ByteArray(300_000) { i -> ((i * 23 + 5) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "big.bin", size = payload.size.toLong(), sha256 = sha)
        val partFile = File(tempDir, TransferProtocol.partFileName(meta.name, sha))
        val killAt = 180_000L

        val firstSocket = ServerSocket(0)
        val exec = Executors.newSingleThreadExecutor()
        val firstRun: Future<Boolean> = exec.submit<Boolean> {
            firstSocket.use { ss ->
                runCatching {
                    TransferProtocol.handleIncomingConnection(
                        socket = ss.accept(),
                        receiverName = "Tab A6",
                        stagingDir = tempDir,
                        onPairRequest = { true },
                        onCommitFile = { _, _, _ -> error("a killed transfer must not commit") },
                        partMetaIntervalBytes = 64 * 1024,
                        onProgress = { p ->
                            // A hard process kill bypasses every catch/finally block. Model it with an
                            // Error (not an Exception) so the exception-path .meta write cannot run.
                            if (p.active && p.transferredBytes >= killAt) {
                                throw OutOfMemoryError("simulated process kill")
                            }
                        }
                    )
                }.isSuccess
            }
        }
        runCatching {
            TransferProtocol.sendFiles(
                host = "127.0.0.1",
                port = firstSocket.localPort,
                senderName = "Phone",
                files = listOf(meta to { ByteArrayInputStream(payload) }),
                chunkBytes = 16 * 1024
            )
        }
        assertFalse("the simulated kill must abort the first session", firstRun.get())

        // The periodic writer (not the catch block) left the sidecar behind, and the part file
        // may hold extra unverified bytes past the snapshot.
        val metaJson = JSONObject(TransferProtocol.partMetaFile(partFile).readText(Charsets.UTF_8))
        val snapshotLen = metaJson.getLong("prefixLen")
        assertTrue("snapshotLen=$snapshotLen", snapshotLen >= 64 * 1024 && snapshotLen < killAt)
        assertTrue("part length=${partFile.length()}", partFile.length() > snapshotLen)

        // A second sender resumes from the snapshot prefix (extra bytes truncated, verified).
        val committed = AtomicReference<File?>(null)
        val resumedFrom = AtomicReference(-1L)
        val secondSocket = ServerSocket(0)
        val secondRun: Future<Boolean> = exec.submit<Boolean> {
            secondSocket.use { ss ->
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
            port = secondSocket.localPort,
            senderName = "Phone",
            files = listOf(meta to { ByteArrayInputStream(payload) }),
            chunkBytes = 16 * 1024,
            onProgress = { p ->
                if (p.active && resumedFrom.get() < 0) resumedFrom.set(p.transferredBytes)
            }
        )

        assertTrue(sentOk)
        assertTrue(secondRun.get())
        assertTrue("resumed offset ${resumedFrom.get()} must start at the snapshot", resumedFrom.get() >= snapshotLen)
        assertTrue(resumedFrom.get() < killAt + 64 * 1024)
        assertArrayEquals(payload, committed.get()!!.readBytes())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun serverStopDuringASessionIsNotReportedAsAnError() {
        val tempDir = Files.createTempDirectory("waveshare-stopquiet-").toFile()
        val probe = ServerSocket(0)
        val port = probe.localPort
        probe.close()
        val events = CopyOnWriteArrayList<TransferProgress>()
        val sessionErrors = CopyOnWriteArrayList<Throwable>()
        val bindError = AtomicReference<Throwable?>(null)
        val server = TransferServer(
            port = port,
            receiverNameProvider = { "Tab A6" },
            stagingDirProvider = { tempDir },
            onPairRequest = { true },
            onCommitFile = { _, _, _ -> false },
            onFileCommitted = { _, _, _ -> },
            onProgress = { p -> events.add(p) },
            onError = { e -> bindError.set(e) },
            onSessionError = { e -> sessionErrors.add(e) }
        )
        val exec = Executors.newSingleThreadExecutor()
        val loop = exec.submit { server.startLoop() }
        Thread.sleep(300)

        val client = Socket("127.0.0.1", port)
        client.soTimeout = 5_000
        Thread.sleep(300) // handler thread is parked reading HELLO
        assertEquals(1, server.activeSessionCount)

        server.stop()
        assertEquals(-1, client.getInputStream().read())
        client.close()
        loop.get()
        waitFor("handler released its slot") { server.activeSessionCount == 0 }
        Thread.sleep(100)

        // Shutdown is not a receive failure: no error callback, no failure toast text.
        assertTrue(sessionErrors.isEmpty())
        assertNull(bindError.get())
        assertTrue(events.none { !it.active })
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun concurrentSessionsKeepTheActiveCountUntilTheLastOneEnds() {
        val tempDir = Files.createTempDirectory("waveshare-concurrent-").toFile()
        val payloadA = ByteArray(24_000) { i -> ((i * 3 + 1) and 0xFF).toByte() }
        val payloadB = ByteArray(20_000) { i -> ((i * 5 + 9) and 0xFF).toByte() }
        val metaA = FileItemMeta(
            name = "first.bin", size = payloadA.size.toLong(),
            sha256 = TransferProtocol.computeSha256(ByteArrayInputStream(payloadA))
        )
        val metaB = FileItemMeta(
            name = "second.bin", size = payloadB.size.toLong(),
            sha256 = TransferProtocol.computeSha256(ByteArrayInputStream(payloadB))
        )

        val probe = ServerSocket(0)
        val port = probe.localPort
        probe.close()
        val bothInCommit = CountDownLatch(2)
        val releaseCommit = CountDownLatch(1)
        val serverHolder = arrayOfNulls<TransferServer>(1)
        val events = CopyOnWriteArrayList<Pair<TransferProgress, Int>>()
        val server = TransferServer(
            port = port,
            receiverNameProvider = { "Tab A6" },
            stagingDirProvider = { tempDir },
            onPairRequest = { true },
            onCommitFile = { staged, safeName, _ ->
                bothInCommit.countDown()
                assertTrue(releaseCommit.await(5, TimeUnit.SECONDS))
                assertTrue(staged.renameTo(File(tempDir, safeName)))
                false
            },
            onFileCommitted = { _, _, _ -> },
            onProgress = { p -> events.add(p to (serverHolder[0]?.activeSessionCount ?: -1)) },
            maxConcurrent = 2
        )
        serverHolder[0] = server
        val exec = Executors.newFixedThreadPool(3)
        val loop = exec.submit { server.startLoop() }
        Thread.sleep(300)

        val sendA = exec.submit<Boolean> {
            TransferProtocol.sendFiles(
                host = "127.0.0.1", port = port, senderName = "Phone A",
                files = listOf(metaA to { ByteArrayInputStream(payloadA) })
            )
        }
        val sendB = exec.submit<Boolean> {
            TransferProtocol.sendFiles(
                host = "127.0.0.1", port = port, senderName = "Phone B",
                files = listOf(metaB to { ByteArrayInputStream(payloadB) })
            )
        }

        // Both sessions are inside onCommitFile at the same time: both are active.
        assertTrue(bothInCommit.await(10, TimeUnit.SECONDS))
        assertEquals(2, server.activeSessionCount)
        releaseCommit.countDown()

        assertTrue(sendA.get(10, TimeUnit.SECONDS))
        assertTrue(sendB.get(10, TimeUnit.SECONDS))
        waitFor("both sessions finished") { server.activeSessionCount == 0 && events.any { !it.first.active } }

        // Only the LAST session's terminal event is delivered — and only after the counter
        // reached 0. The earlier session's "수신 완료" is held back while the other session is
        // still active, so the service never clears live progress or stops under it.
        val terminal = events.filter { !it.first.active }
        assertEquals("terminal events: $terminal", 1, terminal.size)
        assertTrue(terminal[0].first.statusText, terminal[0].first.statusText.contains("수신 완료"))
        assertEquals(0, terminal[0].second)
        // Both sessions ended on their own terms: both files are committed.
        assertTrue(File(tempDir, "first.bin").exists())
        assertTrue(File(tempDir, "second.bin").exists())
        assertEquals(0, server.activeSessionCount)

        server.stop()
        loop.get()
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun commitCallbackReportsSenderNameFromHandshake() {
        val tempDir = Files.createTempDirectory("waveshare-peer-").toFile()
        val payload = "안녕".toByteArray(Charsets.UTF_8)
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "note.txt", size = payload.size.toLong(), sha256 = sha)
        val committedPeer = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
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
                    onPairRequest = { true },
                    onCommitFile = { staged, safeName, _ ->
                        val dest = File(tempDir, safeName)
                        assertTrue(staged.renameTo(dest))
                        false
                    },
                    onFileCommitted = { _, _, peerName ->
                        committedPeer.set(peerName)
                        latch.countDown()
                    }
                )
            }
        }
        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = "연아 태블릿",
            files = listOf(meta to { ByteArrayInputStream(payload) })
        )
        val recvOk = recvFuture.get()
        exec.shutdownNow()
        assertTrue(sentOk)
        assertTrue(recvOk)
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals("연아 태블릿", committedPeer.get())
        tempDir.deleteRecursively()
    }

    private fun writeRawHello(out: DataOutputStream, hello: JSONObject) {
        FrameCodec.writeFrame(
            out, FrameCodec.TYPE_HELLO, 0L, hello.toString().toByteArray(Charsets.UTF_8)
        )
    }

    @Test
    fun senderCommitmentMismatchAbortsBeforePairPrompt() {
        val tempDir = Files.createTempDirectory("waveshare-commit-").toFile()
        val pairPrompted = AtomicReference(false)
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = "Tab A6",
                    stagingDir = tempDir,
                    onPairRequest = { pairPrompted.set(true); true }
                )
            }
        }

        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val committedKeys = LanCrypto.generateEcKeyPair()
            val revealedKeys = LanCrypto.generateEcKeyPair() // not the committed key
            val nonce = ByteArray(LanCrypto.NONCE_BYTES) { 7 }
            writeRawHello(out, JSONObject().apply {
                put("v", LanCrypto.HANDSHAKE_VERSION)
                put(
                    "commit",
                    TransferProtocol.encodeB64(
                        LanCrypto.commitment(LanCrypto.ROLE_SENDER, committedKeys.public.encoded, nonce)
                    )
                )
                put("name", "Phone")
            })
            assertEquals(FrameCodec.TYPE_HELLO, FrameCodec.readFrame(input).type)
            writeRawHello(out, JSONObject().apply {
                put("v", LanCrypto.HANDSHAKE_VERSION)
                put("pub", TransferProtocol.encodeB64(revealedKeys.public.encoded))
                put("nonce", TransferProtocol.encodeB64(nonce))
            })
            // The receiver must abort without revealing its own key.
            try {
                FrameCodec.readFrame(input)
                fail("receiver revealed its key despite commitment mismatch")
            } catch (expected: Exception) {
                // EOF / connection reset: handshake aborted.
            }
        }

        try {
            recvFuture.get(10, TimeUnit.SECONDS)
            fail("expected handshake abort")
        } catch (e: ExecutionException) {
            assertTrue(e.cause is IllegalArgumentException)
            assertTrue(e.cause!!.message!!.contains("commitment"))
        }
        assertFalse(pairPrompted.get())
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun receiverCommitmentMismatchAbortsSenderBeforeSas() {
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val fakeReceiver: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                ss.accept().use { socket ->
                    socket.soTimeout = 10_000
                    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                    val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                    FrameCodec.readFrame(input) // sender commitment
                    val committedKeys = LanCrypto.generateEcKeyPair()
                    val revealedKeys = LanCrypto.generateEcKeyPair() // not the committed key
                    val nonce = ByteArray(LanCrypto.NONCE_BYTES) { 9 }
                    writeRawHello(out, JSONObject().apply {
                        put("v", LanCrypto.HANDSHAKE_VERSION)
                        put(
                            "commit",
                            TransferProtocol.encodeB64(
                                LanCrypto.commitment(
                                    LanCrypto.ROLE_RECEIVER, committedKeys.public.encoded, nonce
                                )
                            )
                        )
                        put("name", "Tab A6")
                    })
                    FrameCodec.readFrame(input) // sender reveal
                    writeRawHello(out, JSONObject().apply {
                        put("v", LanCrypto.HANDSHAKE_VERSION)
                        put("pub", TransferProtocol.encodeB64(revealedKeys.public.encoded))
                        put("nonce", TransferProtocol.encodeB64(nonce))
                    })
                    true
                }
            }
        }

        val sasReady = AtomicReference("")
        val meta = FileItemMeta(name = "a.txt", size = 1, sha256 = "0".repeat(64))
        try {
            TransferProtocol.sendFiles(
                host = "127.0.0.1",
                port = port,
                senderName = "Phone",
                files = listOf(meta to { ByteArrayInputStream(byteArrayOf(1)) }),
                onSasReady = { sas -> sasReady.set(sas) }
            )
            fail("expected handshake abort")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("commitment"))
        }
        assertEquals("", sasReady.get())
        assertTrue(fakeReceiver.get(10, TimeUnit.SECONDS))
        exec.shutdownNow()
    }

    @Test
    fun legacyV2HelloRejected() {
        // Handshake v2 sent pub+salt with no version/commitment; it must not be
        // accepted as a downgrade.
        val tempDir = Files.createTempDirectory("waveshare-v2hello-").toFile()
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

        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val keys = LanCrypto.generateEcKeyPair()
            writeRawHello(out, JSONObject().apply {
                put("pub", TransferProtocol.encodeB64(keys.public.encoded))
                put("salt", TransferProtocol.encodeB64(ByteArray(16) { 3 }))
                put("name", "Phone")
            })
        }

        try {
            recvFuture.get(10, TimeUnit.SECONDS)
            fail("expected handshake abort")
        } catch (e: ExecutionException) {
            assertTrue(e.cause is IllegalArgumentException)
            assertTrue(e.cause!!.message!!.contains("handshake version"))
        }
        exec.shutdownNow()
        tempDir.deleteRecursively()
    }

    @Test
    fun overLongOwnDeviceNamesAreTruncatedAndTransferSucceeds() {
        // Own names over the 512-byte transcript cap used to kill the session in
        // buildTranscript (and the peer's HELLO name check): both sides must cut
        // their own name to UTF-8 bytes before starting, consistently for the
        // HELLO, the transcript and PAIR_REQ, so the SAS codes still match.
        val longSender = "가".repeat(300) // 900 UTF-8 bytes
        val longReceiver = "🐶".repeat(200) // 800 UTF-8 bytes, surrogate pairs
        for (name in listOf(longSender, longReceiver)) {
            val cut = TransferProtocol.ownNameField(name)
            assertTrue(cut.toByteArray(Charsets.UTF_8).size <= LanCrypto.MAX_NAME_BYTES)
            assertTrue(name.startsWith(cut))
            assertFalse(cut.contains('\uFFFD'))
            assertEquals(cut, String(cut.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        }
        assertEquals("Phone", TransferProtocol.ownNameField("Phone"))

        val tempDir = Files.createTempDirectory("waveshare-longname-").toFile()
        val payload = ByteArray(10_000) { i -> ((i * 13) and 0xFF).toByte() }
        val sha = TransferProtocol.computeSha256(ByteArrayInputStream(payload))
        val meta = FileItemMeta(name = "longname.bin", size = payload.size.toLong(), sha256 = sha)
        val senderSas = AtomicReference("")
        val receiverSas = AtomicReference("")

        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val exec = Executors.newSingleThreadExecutor()
        val recvFuture: Future<Boolean> = exec.submit<Boolean> {
            serverSocket.use { ss ->
                TransferProtocol.handleIncomingConnection(
                    socket = ss.accept(),
                    receiverName = longReceiver,
                    stagingDir = tempDir,
                    onPairRequest = { req ->
                        receiverSas.set(req.sasCode)
                        true
                    }
                )
            }
        }

        val sentOk = TransferProtocol.sendFiles(
            host = "127.0.0.1",
            port = port,
            senderName = longSender,
            files = listOf(meta to { ByteArrayInputStream(payload) }),
            onSasReady = { sas -> senderSas.set(sas) }
        )

        assertTrue(sentOk)
        assertTrue(recvFuture.get(10, TimeUnit.SECONDS))
        exec.shutdownNow()
        assertEquals(senderSas.get(), receiverSas.get())
        assertArrayEquals(payload, File(tempDir, "longname.bin").readBytes())
        tempDir.deleteRecursively()
    }
}
