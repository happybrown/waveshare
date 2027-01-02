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
import java.security.MessageDigest

/**
 * A newer WaveShare fetched by the app for the user to install (like hush-browser's updater):
 * its signed release APK streamed over HTTPS from GitHub into the app's cache
 * (`cacheDir/updates/`), checked, and only then renamed from `.part` to `.apk` so the package
 * installer session (UpdateInstaller) only ever sees a complete, checked APK.
 *
 * Nothing is handed to the installer unless all of these hold: the release published a SHA-256
 * for the file and it matches (fail-closed: no checksum, no install), the download stayed on
 * GitHub's HTTPS hosts, is exactly the size the release names, the archive is this package, is
 * newer than the running version, and is signed by the key the running WaveShare is. The
 * download can be cancelled at the next chunk, leaving no file behind.
 *
 * The byte work itself lives in [UpdateFetcher] (plain JVM, unit-tested); the download runs in
 * [UpdateDownloadManager]'s process scope, not the activity's, so rotating the screen does not
 * cancel it.
 */
class UpdateDownload(private val context: Context) {

    /** Why an update could not be prepared for install, told apart for the user. */
    enum class Failure {
        DOWNLOAD,
        /** The release published no SHA-256, so the bytes cannot be checked. */
        CHECKSUM_MISSING,
        /** The downloaded bytes do not match the release's SHA-256. */
        CHECKSUM_MISMATCH,
        /** The archive is not signed by the running app's key. */
        SIGNATURE_MISMATCH,
        /** The archive could not be read as this app's package at all. */
        APK_UNREADABLE,
        /** The archive is not newer than the running version. */
        NOT_NEWER,
        /** The archive's versionName is not the release version it was fetched as. */
        VERSION_MISMATCH
    }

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

            val main = Handler(Looper.getMainLooper())
            var reported = 0L
            val outcome = UpdateFetcher.fetch(
                apk = apk,
                expectedSha256 = expected,
                folder = folder,
                active = { isActive },
                onProgress = { read, total ->
                    // A step at a time, not every chunk: each is a post to the main thread.
                    if (read - reported >= UpdateFetcher.PROGRESS_STEP || read == total) {
                        reported = read
                        main.post { onProgress(read, total) }
                    }
                },
                isUpdateForThisApp = { file -> isUpdateForThisApp(file, release.version) }
            )
            when (outcome) {
                is UpdateFetcher.Outcome.Ok -> outcome.file to null
                is UpdateFetcher.Outcome.Failed -> null to outcome.failure
            }
        }

    /**
     * Null when [file] is this package, newer than the running version, signed by its
     * key; otherwise the reason it is not.
     */
    private fun isUpdateForThisApp(file: File, expectedVersion: String): Failure? {
        val pm = context.packageManager
        // GET_SIGNATURES must ride along on API 28+: on Android 13,
        // getPackageArchiveInfo with only GET_SIGNING_CERTIFICATES returns a null
        // signingInfo (issuetracker 243324820), which made every genuine update look
        // like a signature mismatch.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or
                @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        } else {
            @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: return Failure.APK_UNREADABLE
        if (archive.packageName != context.packageName) return Failure.APK_UNREADABLE
        // The bytes must be the version the release named, not just any newer build:
        // a mislabeled or swapped asset must not install under this version's notes.
        if (!versionNameMatches(expectedVersion, archive.versionName)) {
            return Failure.VERSION_MISMATCH
        }
        val installed = try {
            pm.getPackageInfo(context.packageName, flags)
        } catch (e: PackageManager.NameNotFoundException) {
            return Failure.APK_UNREADABLE
        }
        if (versionCode(archive) <= versionCode(installed)) return Failure.NOT_NEWER
        val theirs = signers(archive)
        if (theirs.isEmpty()) return Failure.APK_UNREADABLE
        // Signed by the key this one is, or by one it was rotated to from this one's.
        return if (theirs.intersect(signers(installed)).isNotEmpty()) null
        else Failure.SIGNATURE_MISMATCH
    }

    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()

    /**
     * The SHA-256 of each certificate [info] is signed with. Current signers, rotation
     * history and the legacy signatures array are unioned: any one source may come back
     * empty depending on the Android version and the flags the info was read with.
     */
    private fun signers(info: PackageInfo): Set<String> {
        val certs = mutableListOf<ByteArray>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { s ->
                s.apkContentsSigners?.forEach { certs += it.toByteArray() }
                s.signingCertificateHistory?.forEach { certs += it.toByteArray() }
            }
        }
        @Suppress("DEPRECATION")
        info.signatures?.forEach { certs += it.toByteArray() }
        return signerHashes(certs)
    }

    companion object {
        private const val DIR_NAME = "updates"
        private const val TIMEOUT_MS = 15_000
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

        /** True when the archive's versionName is exactly the expected release version. */
        internal fun versionNameMatches(expected: String, actual: String?): Boolean =
            actual != null && actual.trim().removePrefix("v") == expected.trim().removePrefix("v")

        /** SHA-256 hex of each certificate's bytes, duplicates removed. */
        internal fun signerHashes(certs: List<ByteArray>): Set<String> {
            val sha = MessageDigest.getInstance("SHA-256")
            return certs.map { hex(sha.digest(it)) }.toSet()
        }
    }
}
