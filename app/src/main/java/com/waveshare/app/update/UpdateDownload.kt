package com.waveshare.app.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * A newer WaveShare fetched by the app for the user to install (like hush-browser's updater):
 * its signed release APK streamed over HTTPS from GitHub into the app's cache
 * (`cacheDir/updates/`), checked, and only then renamed from `.part` to `.apk` so the package
 * installer session (UpdateInstaller) only ever sees a complete, checked APK.
 *
 * Nothing is handed to the installer unless all of these hold: the download stayed on GitHub's
 * HTTPS hosts, is exactly the size the release names, its SHA-256 matches the release's
 * published digest (when the release has one), the archive is this package, is newer than the
 * running version, and is signed by the key the running WaveShare is. The download can be
 * cancelled at the next chunk, leaving no file behind.
 */
class UpdateDownload(private val context: Context) {

    /** Why an update could not be prepared for install. */
    enum class Failure { DOWNLOAD, VERIFY }

    /**
     * Downloads [release]'s APK into the cache and checks it, reporting [onProgress] (bytes so
     * far, of the whole) on the main thread. Returns the checked `.apk` file, or the reason
     * there is none. Cancelling the calling coroutine stops the download at its next chunk and
     * leaves nothing in the cache.
     */
    suspend fun download(release: UpdateCheck.Release, onProgress: (Long, Long) -> Unit): Pair<File?, Failure?> =
        withContext(Dispatchers.IO) {
            val apk = release.apk ?: return@withContext null to Failure.DOWNLOAD
            val folder = dir(context).apply { mkdirs() }
            // Only this version's file is kept while it is fetched.
            folder.listFiles()?.forEach { it.delete() }

            // The published SHA-256: in the asset's digest field, the notes, or a .sha256 file.
            val expected: String? = apk.sha256 ?: apk.sha256Url?.let { url ->
                UpdateHttp.get(url, MAX_SHA_BYTES, TIMEOUT_MS)?.let { bytes ->
                    UpdateCheck.sha256Of(String(bytes, Charsets.UTF_8), apk.name)
                }
            }
            // A checksum file the release names but cannot be read is a failed download.
            if (expected == null && apk.sha256 == null && apk.sha256Url != null) {
                return@withContext null to Failure.DOWNLOAD
            }

            // Defense in depth behind UpdateCheck's asset-name whitelist: the APK name is
            // release-controlled text and must resolve to a file directly inside the cache
            // folder, never outside it.
            val part = fileInDir(folder, "${apk.name}.part")
                ?: return@withContext null to Failure.DOWNLOAD
            val main = Handler(Looper.getMainLooper())
            var reported = 0L
            val digest = stream(apk.url, apk.size, part, { isActive }) { read ->
                // A step at a time, not every chunk: each is a post to the main thread.
                if (read - reported >= PROGRESS_STEP || read == apk.size) {
                    reported = read
                    main.post { onProgress(read, apk.size) }
                }
            }
            if (digest == null) {
                part.delete()
                return@withContext null to Failure.DOWNLOAD
            }
            if (expected != null && !hex(digest).equals(expected, ignoreCase = true)) {
                part.delete()
                return@withContext null to Failure.VERIFY
            }
            if (!isUpdateForThisApp(part)) {
                part.delete()
                return@withContext null to Failure.VERIFY
            }

            // Atomic rename: the installer only ever sees a complete, checked .apk.
            val target = fileInDir(folder, apk.name) ?: run {
                part.delete()
                return@withContext null to Failure.VERIFY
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
                    return@withContext null to Failure.VERIFY
                }
            }
            target to null
        }

    /**
     * Streams [url] into [out], [size] bytes exactly, and gives back their SHA-256; null when
     * it could not be had whole: no answer, a redirect off GitHub's HTTPS hosts, another size,
     * more bytes than named, or [active] false.
     */
    private fun stream(
        url: String,
        size: Long,
        out: File,
        active: () -> Boolean,
        onRead: (Long) -> Unit,
    ): ByteArray? {
        if (!UpdateHttp.isAllowedUrl(url)) return null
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
                    val next = try {
                        URL(URL(current), location).toString()
                    } catch (e: Exception) {
                        return null
                    }
                    if (++redirects > MAX_REDIRECTS) return null
                    if (!UpdateHttp.isAllowedUrl(next)) return null
                    current = next
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) return null
                if (c.url.protocol != "https" || !UpdateHttp.isAllowedUrl(c.url.toString())) return null
                val declared = c.contentLengthLong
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

    /** Whether [file] is this package, newer than the running version, signed by its key. */
    private fun isUpdateForThisApp(file: File): Boolean {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
        if (archive.packageName != context.packageName) return false
        val installed = try {
            pm.getPackageInfo(context.packageName, flags)
        } catch (e: PackageManager.NameNotFoundException) {
            return false
        }
        if (versionCode(archive) <= versionCode(installed)) return false
        val theirs = signers(archive)
        // Signed by the key this one is, or by one it was rotated to from this one's.
        return theirs.isNotEmpty() && theirs.intersect(signers(installed)).isNotEmpty()
    }

    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()

    /** The SHA-256 of each certificate [info] is signed with, its rotation history included. */
    private fun signers(info: PackageInfo): Set<String> {
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val s = info.signingInfo ?: return emptySet()
            if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION") info.signatures
        } ?: return emptySet()
        val sha = MessageDigest.getInstance("SHA-256")
        return certs.map { hex(sha.digest(it.toByteArray())) }.toSet()
    }

    companion object {
        private const val DIR_NAME = "updates"
        private const val TIMEOUT_MS = 15_000
        /** Between two reads of the file: a slow network still moves within this. */
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val CHUNK = 64 * 1024
        private const val PROGRESS_STEP = 128 * 1024L
        private const val MAX_REDIRECTS = 5
        /** "<64 hex>  WaveShare-x.y.z-release.apk\n" is under a hundred bytes. */
        private const val MAX_SHA_BYTES = 1024

        /** Where an update's APK waits while it is fetched and checked: the cache, never shared. */
        fun dir(context: Context): File = File(context.cacheDir, DIR_NAME)

        /**
         * [name] as a file directly inside [dir], or null when it would escape: the name
         * must pass [UpdateCheck.isSafeAssetName] (allowing the `.part` suffix) and its
         * canonical parent must be [dir]'s canonical path.
         */
        internal fun fileInDir(dir: File, name: String): File? {
            if (!UpdateCheck.isSafeAssetName(name.removeSuffix(".part"))) return null
            val file = File(dir, name)
            val parent = runCatching { file.canonicalFile.parentFile }.getOrNull() ?: return null
            val root = runCatching { dir.canonicalFile }.getOrNull() ?: return null
            return if (parent == root) file else null
        }

        /** Empties the cache folder (cancelled check, failed download, closed sheet). */
        fun clearCache(context: Context) {
            dir(context).listFiles()?.forEach { it.delete() }
        }

        /**
         * At a launch: in the cache, any file of an update no newer than [running] goes, one
         * for a newer version stays, as it may still be waiting to be installed.
         */
        fun clean(context: Context, running: String) {
            dir(context).listFiles()?.forEach { f ->
                val name = f.name
                if (!name.startsWith("WaveShare-")) {
                    f.delete()
                    return@forEach
                }
                val version = name.removePrefix("WaveShare-")
                    .removeSuffix(".part")
                    .removeSuffix(".apk")
                if (UpdateCheck.compare(version, running) <= 0) f.delete()
            }
        }

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}
