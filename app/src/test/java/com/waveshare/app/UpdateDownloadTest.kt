package com.waveshare.app

import com.waveshare.app.update.UpdateCheck
import com.waveshare.app.update.GenerationGate
import com.waveshare.app.update.UpdateDownload
import com.waveshare.app.update.UpdateFetcher
import com.waveshare.app.update.UpdateHttp
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The update download's checks (UpdateFetcher / UpdateDownload): redirects only within the
 * allowed hosts, exact size, SHA-256 must match, a release without a published SHA-256 fails
 * closed, and cancelling leaves nothing behind.
 *
 * Everything runs against a loopback HTTP server: the fetcher takes the URL policy as a
 * parameter (the app passes UpdateHttp's GitHub HTTPS allowlist), so the same code path is
 * exercised without touching the network.
 */
class UpdateDownloadTest {

    private lateinit var server: LoopbackServer
    private lateinit var folder: File

    @Before
    fun setUp() {
        server = LoopbackServer()
        folder = Files.createTempDirectory("ws-update-test").toFile()
    }

    @After
    fun tearDown() {
        server.close()
        folder.deleteRecursively()
    }

    // ---- Helpers ----

    private val payload: ByteArray = ByteArray(300 * 1024) { i -> (i % 251).toByte() }
    private val payloadSha: String = sha256Hex(payload)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The loopback host policy the tests hand the fetcher instead of GitHub's allowlist. */
    private fun loopbackAllowed(): (String) -> Boolean = { url -> url.startsWith(server.base + "/") }

    private fun apk(
        url: String,
        size: Long = payload.size.toLong(),
        name: String = "WaveShare-0.18.0-release.apk",
        sha: String? = payloadSha,
        shaUrl: String? = null,
    ): UpdateCheck.Apk = UpdateCheck.Apk(name, url, size, sha, shaUrl)

    private fun fetch(
        apk: UpdateCheck.Apk,
        // What UpdateDownload.download() resolves and hands the fetcher: the asset's digest.
        expected: String? = apk.sha256,
        active: () -> Boolean = { true },
        isUpdateForThisApp: (File) -> UpdateDownload.Failure? = { null },
        allowed: (String) -> Boolean = loopbackAllowed(),
    ): UpdateFetcher.Outcome = UpdateFetcher.fetch(
        apk = apk,
        expectedSha256 = expected,
        folder = folder,
        active = active,
        onProgress = { _, _ -> },
        isUpdateForThisApp = isUpdateForThisApp,
        allowedUrl = allowed,
    )

    private fun filesInFolder(): List<String> = folder.list()?.sorted().orEmpty()

    private fun assertFailed(failure: UpdateDownload.Failure, outcome: UpdateFetcher.Outcome) {
        assertTrue("expected Failed($failure), was $outcome", outcome is UpdateFetcher.Outcome.Failed)
        assertEquals(failure, (outcome as UpdateFetcher.Outcome.Failed).failure)
    }

    // ---- Happy path ----

    @Test
    fun verifiedDownloadBecomesFinishedApk() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(apk(server.url("/apk")))
        assertTrue("expected Ok, was $outcome", outcome is UpdateFetcher.Outcome.Ok)
        val file = (outcome as UpdateFetcher.Outcome.Ok).file
        assertEquals("WaveShare-0.18.0-release.apk", file.name)
        assertTrue(file.readBytes().contentEquals(payload))
        assertEquals("only the finished .apk stays", listOf("WaveShare-0.18.0-release.apk"), filesInFolder())
    }

    // ---- Redirects: allowed host / refused host ----

    @Test
    fun redirectWithinAllowedHostIsFollowed() {
        server.on("/redirect", { s -> server.redirect(s, "/apk") })
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(apk(server.url("/redirect")))
        assertTrue("same-host redirect must be followed, was $outcome", outcome is UpdateFetcher.Outcome.Ok)
        assertTrue(server.hits("/apk") >= 1)
    }

    @Test
    fun redirectToAnotherAllowedHostIsFollowed() {
        // The redirect points at 127.0.0.2 where the original URL used 127.0.0.1. GitHub does
        // the same (github.com -> release-assets.githubusercontent.com): both hosts allowed.
        server.on("/redirect", { s -> server.redirect(s, "http://127.0.0.2:${server.port}/apk") })
        server.on("/apk", { s -> server.ok(s, payload) })
        val allowed: (String) -> Boolean = { url ->
            url.startsWith("http://127.0.0.1:${server.port}/") || url.startsWith("http://127.0.0.2:${server.port}/")
        }
        val outcome = fetch(apk(server.url("/redirect")), allowed = allowed)
        assertTrue("redirect to another allowed host must be followed, was $outcome", outcome is UpdateFetcher.Outcome.Ok)
    }

    @Test
    fun redirectToHostOutsideAllowlistIsRefused() {
        server.on("/redirect", { s -> server.redirect(s, "http://evil.example/apk") })
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(apk(server.url("/redirect")))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals("nothing may be left behind", emptyList<String>(), filesInFolder())
    }

    @Test
    fun productionAllowlistFollowsGitHubRedirectsOnly() {
        // The app's own policy (UpdateHttp.isAllowedUrl): https + GitHub hosts.
        val from = "https://github.com/happybrown/waveshare/releases/download/v0.18.0/WaveShare-0.18.0-release.apk"
        assertEquals(
            "https://release-assets.githubusercontent.com/github-production-release-asset/1/2",
            UpdateHttp.resolveRedirect(from, "https://release-assets.githubusercontent.com/github-production-release-asset/1/2")
        )
        assertEquals(
            "https://github.com/happybrown/waveshare/releases/download/v0.18.0/other.apk",
            UpdateHttp.resolveRedirect(from, "other.apk")
        )
        assertNull("other hosts are refused", UpdateHttp.resolveRedirect(from, "https://evil.example/x.apk"))
        assertNull("plain http is refused", UpdateHttp.resolveRedirect(from, "http://release-assets.githubusercontent.com/x"))
        assertNull("look-alike hosts are refused", UpdateHttp.resolveRedirect(from, "https://github.com.evil.example/x"))
        assertNull("explicit ports are refused", UpdateHttp.resolveRedirect(from, "https://github.com:8443/x"))
    }

    // ---- Size ----

    @Test
    fun declaredSizeDifferentFromReleaseFails() {
        // Server says one byte more than the release names.
        server.on("/apk", { s -> server.ok(s, payload, declaredLength = payload.size + 1L) })
        val outcome = fetch(apk(server.url("/apk")))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    @Test
    fun declaredSizeSmallerThanReleaseFails() {
        server.on("/apk", { s -> server.ok(s, payload, declaredLength = payload.size - 1L) })
        val outcome = fetch(apk(server.url("/apk")))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    @Test
    fun bodyShorterThanReleaseFails() {
        // Length header matches the release, but the connection closes half way: the received
        // byte count must not be taken as complete.
        val half = payload.copyOf(payload.size / 2)
        server.on("/apk", { s -> server.ok(s, half, declaredLength = payload.size.toLong()) })
        val outcome = fetch(apk(server.url("/apk")))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    @Test
    fun bodyLongerThanReleaseFails() {
        // No Content-Length header (chunk-less close): the stream itself must stop at the size.
        server.on("/apk", { s -> server.ok(s, payload + byteArrayOf(1, 2, 3), declaredLength = null) })
        val outcome = fetch(apk(server.url("/apk")))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    // ---- SHA-256 ----

    @Test
    fun sha256MismatchIsChecksumMismatchFailure() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val wrong = "0".repeat(64)
        val outcome = fetch(apk(server.url("/apk"), sha = wrong))
        assertFailed(UpdateDownload.Failure.CHECKSUM_MISMATCH, outcome)
        assertEquals("a mismatched file must not stay in the cache", emptyList<String>(), filesInFolder())
    }

    @Test
    fun sha256IsComparedIgnoringCase() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(apk(server.url("/apk"), sha = payloadSha.uppercase()))
        assertTrue("uppercase hex is the same digest", outcome is UpdateFetcher.Outcome.Ok)
    }

    @Test
    fun releaseWithoutPublishedSha256FailsClosed() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(apk(server.url("/apk"), sha = null))
        assertFailed(UpdateDownload.Failure.CHECKSUM_MISSING, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
        assertEquals("nothing is even downloaded without a checksum", 0, server.hits("/apk"))
    }

    // ---- Archive / package check ----

    @Test
    fun archiveRejectedByPackageCheckKeepsItsReason() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(
            apk(server.url("/apk")),
            isUpdateForThisApp = { UpdateDownload.Failure.SIGNATURE_MISMATCH }
        )
        assertFailed(UpdateDownload.Failure.SIGNATURE_MISMATCH, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    // ---- Cancel ----

    @Test
    fun cancelMidDownloadLeavesNothingBehind() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val checks = AtomicInteger(0)
        val outcome = fetch(apk(server.url("/apk")), active = { checks.getAndIncrement() < 1 })
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertTrue("the download was stopped at its next chunk", checks.get() >= 2)
        assertEquals("cancelling leaves neither .part nor .apk", emptyList<String>(), filesInFolder())
    }

    @Test
    fun cancelledBeforeStartDownloadsNothing() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(apk(server.url("/apk")), active = { false })
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    // ---- HTTP errors ----

    @Test
    fun notFoundIsDownloadFailure() {
        server.on("/missing", { s -> server.status(s, 404) })
        val outcome = fetch(apk(server.url("/missing")))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    @Test
    fun urlOutsideAllowedHostIsNeverContacted() {
        val outcome = fetch(apk("http://evil.example/WaveShare-0.18.0-release.apk"))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertEquals(emptyList<String>(), filesInFolder())
    }

    @Test
    fun assetNameThatEscapesTheFolderIsRefused() {
        server.on("/apk", { s -> server.ok(s, payload) })
        val outcome = fetch(apk(server.url("/apk"), name = "../../WaveShare-0.18.0-release.apk"))
        assertFailed(UpdateDownload.Failure.DOWNLOAD, outcome)
        assertFalse(File(folder.parentFile, "WaveShare-0.18.0-release.apk").exists())
    }

    // ---- A tiny HTTP/1.1 server on 127.0.0.1, just enough for HttpURLConnection ----

    private class LoopbackServer : Closeable {
        // Bound to the wildcard address so every 127.x loopback alias (127.0.0.1, 127.0.0.2, ...)
        // reaches it: the multi-host redirect test needs a second host name on this machine.
        private val socket = ServerSocket(0, 50, InetAddress.getByName("0.0.0.0"))
        val port: Int = socket.localPort
        val base: String = "http://127.0.0.1:$port"
        private val handlers = ConcurrentHashMap<String, (Socket) -> Unit>()
        private val counts = ConcurrentHashMap<String, AtomicInteger>()
        @Volatile private var running = true

        init {
            thread(isDaemon = true, name = "ws-test-http") {
                while (running) {
                    val client = try {
                        socket.accept()
                    } catch (e: Exception) {
                        break
                    }
                    thread(isDaemon = true) { serve(client) }
                }
            }
        }

        fun url(path: String): String = base + path

        fun on(path: String, handler: (Socket) -> Unit) {
            handlers[path] = handler
        }

        fun hits(path: String): Int = counts[path]?.get() ?: 0

        private fun serve(client: Socket) {
            client.use { c ->
                c.soTimeout = 5_000
                val input = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val requestLine = input.readLine() ?: return
                val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?') ?: return
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                }
                counts.getOrPut(path) { AtomicInteger(0) }.incrementAndGet()
                val handler = handlers[path]
                if (handler == null) status(c, 404) else handler(c)
            }
        }

        fun status(c: Socket, code: Int) {
            val out = c.getOutputStream()
            out.write("HTTP/1.1 $code Nope\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }

        fun redirect(c: Socket, location: String) {
            val out = c.getOutputStream()
            out.write(
                ("HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
            )
            out.flush()
        }

        fun ok(c: Socket, body: ByteArray, declaredLength: Long? = body.size.toLong()) {
            val out = c.getOutputStream()
            val head = StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n")
            if (declaredLength != null) head.append("Content-Length: ").append(declaredLength).append("\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()
        }

        override fun close() {
            running = false
            runCatching { socket.close() }
        }
    }

    @Test
    fun signerHashesDeduplicatesAndHashes() {
        val a = byteArrayOf(1, 2, 3)
        val b = byteArrayOf(4, 5, 6)
        val hashes = UpdateDownload.signerHashes(listOf(a, b, a.copyOf()))
        assertEquals(2, hashes.size)
        assertTrue(hashes.all { it.length == 64 })
        assertEquals(emptySet<String>(), UpdateDownload.signerHashes(emptyList()))
    }

    @Test
    fun versionNameMustMatchReleaseVersion() {
        assertTrue(UpdateDownload.versionNameMatches("0.30.2", "0.30.2"))
        assertTrue(UpdateDownload.versionNameMatches("v0.30.2", "0.30.2"))
        assertFalse(UpdateDownload.versionNameMatches("0.30.2", "0.30.1"))
        assertFalse(UpdateDownload.versionNameMatches("0.30.2", "0.31.0"))
        assertFalse(UpdateDownload.versionNameMatches("0.30.2", null))
        assertFalse(UpdateDownload.versionNameMatches("0.30.2", ""))
    }

    @Test
    fun generationGateOnlyLatestPublishes() {
        val gate = GenerationGate()
        val first = gate.next()
        assertTrue(gate.isCurrent(first))
        val second = gate.next()
        // A cancelled/superseded session finishing late must not publish over the restart,
        // even when both sessions are for the same version.
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
    }
}
