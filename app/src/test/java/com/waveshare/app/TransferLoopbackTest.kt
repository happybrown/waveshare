package com.waveshare.app

import com.waveshare.app.transfer.FileItemMeta
import com.waveshare.app.transfer.TransferProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

class TransferLoopbackTest {

    @Test
    fun encryptedLoopbackTransferCommitsVerifiedFile() {
        val tempDir = Files.createTempDirectory("waveshare-test-").toFile()
        val payload = ByteArray(150_000) { i -> ((i * 31) and 0xFF).toByte() } // multi-chunk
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
                    targetDir = tempDir,
                    onPairRequest = { req ->
                        receiverSas.set(req.sasCode)
                        true
                    },
                    onFileCommitted = { f -> committed.set(f) }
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
                    targetDir = tempDir,
                    onPairRequest = { false } // user rejects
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
}
