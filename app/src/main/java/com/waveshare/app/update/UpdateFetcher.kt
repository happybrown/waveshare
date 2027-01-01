package com.waveshare.app.update

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The byte-level half of an in-app update download (UpdateDownload), with no Android types so
 * the whole verification path runs in plain JVM unit tests.
 *
 * Nothing becomes a finished `.apk` unless: the release published a SHA-256 and the bytes
 * match it, the download stayed on addresses [allowedUrl] accepts (GitHub's HTTPS hosts in the
 * app), is exactly the size the release names, and [isUpdateForThisApp] accepts the archive.
 * A missing published checksum fails closed as [UpdateDownload.Failure.CHECKSUM_MISSING]: bytes that
 * cannot be checked are never handed to the installer.
 */
internal object UpdateFetcher {

    sealed class Outcome {
        class Ok(val file: File) : Outcome()
        class Failed(val failure: UpdateDownload.Failure) : Outcome()
    }

    /** Progress is reported at most every this many bytes, plus the final byte. */
    const val PROGRESS_STEP = 128 * 1024L

    /** Between two connections: a slow network still connects within this. */
    private const val CONNECT_TIMEOUT_MS = 15_000
    /** Between two reads of the file: a slow network still moves within this. */
    private const val READ_TIMEOUT_MS = 30_000
    private const val CHUNK = 64 * 1024
    private const val MAX_REDIRECTS = 5

    /**
     * Streams [apk]'s file into [folder] and checks it.
     *
     * [expectedSha256] is the SHA-256 the release publishes for the file; null fails closed.
     * [active] is polled per chunk: false cancels the download and leaves nothing behind.
     * [isUpdateForThisApp] checks the archive itself (package, version, signing key) and
     * returns null to accept or the failure reason; it is a
     * parameter because that check needs the device's PackageManager.
     */
    fun fetch(
        apk: UpdateCheck.Apk,
        expectedSha256: String?,
        folder: File,
        active: () -> Boolean,
        onProgress: (Long, Long) -> Unit,
        isUpdateForThisApp: (File) -> UpdateDownload.Failure?,
        allowedUrl: (String) -> Boolean = { UpdateHttp.isAllowedUrl(it) },
    ): Outcome {
        // Fail closed: without the release's published SHA-256 the bytes cannot be checked.
        if (expectedSha256 == null) return Outcome.Failed(UpdateDownload.Failure.CHECKSUM_MISSING)

        // Defense in depth behind UpdateCheck's asset-name whitelist: the APK name is
        // release-controlled text and must resolve to a file directly inside the cache
        // folder, never outside it.
        val part = UpdateDownload.fileInDir(folder, "${apk.name}.part")
            ?: return Outcome.Failed(UpdateDownload.Failure.DOWNLOAD)
        val digest = stream(apk.url, apk.size, part, allowedUrl, active) { read ->
            onProgress(read, apk.size)
        }
        if (digest == null) {
            part.delete()
            return Outcome.Failed(UpdateDownload.Failure.DOWNLOAD)
        }
        if (!UpdateDownload.hex(digest).equals(expectedSha256, ignoreCase = true)) {
            part.delete()
            return Outcome.Failed(UpdateDownload.Failure.CHECKSUM_MISMATCH)
        }
        isUpdateForThisApp(part)?.let { failure ->
            part.delete()
            return Outcome.Failed(failure)
        }

        // Atomic rename: the installer only ever sees a complete, checked .apk.
        val target = UpdateDownload.fileInDir(folder, apk.name) ?: run {
            part.delete()
            return Outcome.Failed(UpdateDownload.Failure.APK_UNREADABLE)
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            val copied = runCatching {
                part.copyTo(target, overwrite = true)
                part.delete()
                true
            }.getOrDefault(false)
            if (!copied) {
                part.delete()
                target.delete()
                return Outcome.Failed(UpdateDownload.Failure.DOWNLOAD)
            }
        }
        return Outcome.Ok(target)
    }

    /**
     * Streams [url] into [out], [size] bytes exactly, and gives back their SHA-256; null when
     * it could not be had whole: no answer, a redirect [allowedUrl] rejects, another size,
     * more bytes than named, or [active] false.
     */
    internal fun stream(
        url: String,
        size: Long,
        out: File,
        allowedUrl: (String) -> Boolean = { UpdateHttp.isAllowedUrl(it) },
        active: () -> Boolean,
        onRead: (Long) -> Unit,
    ): ByteArray? {
        if (!allowedUrl(url)) return null
        var current = url
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                conn?.disconnect()
                val c = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("Accept", "application/octet-stream")
                    setRequestProperty("User-Agent", "WaveShare-Android-Updater")
                }
                conn = c
                val code = c.responseCode
                if (code in 300..399) {
                    val location = c.getHeaderField("Location") ?: return null
                    if (++redirects > MAX_REDIRECTS) return null
                    // GitHub redirects release files to its file servers; anything outside
                    // the allowed hosts is a failed download.
                    current = UpdateHttp.resolveRedirect(current, location, allowedUrl) ?: return null
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) return null
                if (!allowedUrl(c.url.toString())) return null
                val declared = UpdateHttp.declaredLength(c)
                if (declared >= 0 && declared != size) return null
                val digest = MessageDigest.getInstance("SHA-256")
                var read = 0L
                c.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(CHUNK)
                        while (true) {
                            if (!active()) return null
                            val n = input.read(buf)
                            if (n < 0) break
                            read += n
                            if (read > size) return null
                            digest.update(buf, 0, n)
                            output.write(buf, 0, n)
                            onRead(read)
                        }
                    }
                }
                return if (read == size) digest.digest() else null
            }
        } catch (e: Exception) {
            return null
        } finally {
            conn?.disconnect()
        }
    }
}
