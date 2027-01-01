package com.waveshare.app.viewer

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Opens any [ViewerItem] as a stream or a seekable local file.
 * ZIP entries and content documents are copied into the app cache (capped) because PdfRenderer
 * and ExoPlayer need a seekable source, and SAF providers do not always give one.
 *
 * Every cached entry has its own file name (see [ViewerCache.entryFileName]), so extracting one
 * entry never deletes another entry's cached file. Old or oversized cache files are evicted by
 * [cleanupCache] (age / total-size policy) whenever something new is extracted.
 */
object ViewerSource {

    const val MAX_ZIP_EXTRACT_BYTES = 200L * 1024 * 1024

    private const val TEMP_MAX_AGE_MS = 60_000L
    private const val IN_USE_TTL_MS = 2L * 60 * 60 * 1000

    /**
     * Cache files handed to a viewer in this process. Cleanup must never evict one of
     * these: the 15-minute touch protection alone could delete a file that is still
     * playing or open when another extraction triggers cleanup. Bounded; the oldest
     * registrations fall off (their touch protection may still apply).
     */
    private val inUse = LinkedHashMap<File, Long>()

    @Synchronized
    private fun registerInUse(file: File): File {
        inUse.remove(file)
        inUse[file] = System.currentTimeMillis()
        while (inUse.size > 64) inUse.remove(inUse.keys.first())
        return file
    }

    @Synchronized
    private fun inUseSnapshot(): Set<File> {
        // Registrations expire so a long-lived process does not pin the cache forever;
        // anything still open after this long is protected by its touch time on reuse.
        val cutoff = System.currentTimeMillis() - IN_USE_TTL_MS
        inUse.entries.removeAll { it.value < cutoff }
        return HashSet(inUse.keys)
    }

    fun openStream(context: Context, item: ViewerItem): InputStream? {
        item.localFile?.let { f -> return runCatching { f.inputStream() }.getOrNull() }
        if (item.isZipEntry) {
            return resolveLocal(context, item)?.let { f -> runCatching { f.inputStream() }.getOrNull() }
        }
        return runCatching { context.contentResolver.openInputStream(item.uri) }.getOrNull()
    }

    /** Local file for [item] when it already is one, otherwise extracts a ZIP entry into the cache. */
    fun resolveLocal(context: Context, item: ViewerItem): File? {
        item.localFile?.let { return it }
        if (item.isZipEntry) return extractZipEntry(context, item)
        return null
    }

    /** Cache file of [item]'s ZIP entry when it has already been extracted; never extracts. */
    fun cachedZipEntry(context: Context, item: ViewerItem): File? {
        val out = zipCacheFile(context, item) ?: return null
        // Final cache names are only created by an atomic rename after a complete extraction,
        // so an existing file is complete even when the entry size metadata was unknown.
        if (!out.exists() || !out.isFile) return null
        touch(out)
        return registerInUse(out)
    }

    fun extractZipEntry(
        context: Context,
        item: ViewerItem,
        maxBytes: Long = MAX_ZIP_EXTRACT_BYTES
    ): File? =
        // One retry: SAF providers occasionally fail a first open transiently.
        extractZipEntryOnce(context, item, maxBytes)
            ?: extractZipEntryOnce(context, item, maxBytes)

    private fun extractZipEntryOnce(
        context: Context,
        item: ViewerItem,
        maxBytes: Long
    ): File? {
        val archive = item.archiveUri ?: return null
        val path = item.zipEntry ?: return null
        val out = zipCacheFile(context, item) ?: return null
        if (isReusable(out, item)) {
            touch(out)
            return registerInUse(out)
        }
        val dir = out.parentFile ?: return null
        dir.mkdirs()
        cleanupCache(context)
        val tmp = File(dir, out.name + ".tmp-" + Thread.currentThread().id + "-" + System.nanoTime())
        val ok = runCatching {
            context.contentResolver.openInputStream(archive)?.use { raw ->
                ZipInputStream(raw.buffered()).use { zis ->
                    var e = zis.nextEntry
                    while (e != null) {
                        if (e.name == path && !e.isDirectory) {
                            var total = 0L
                            tmp.outputStream().use { os ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > maxBytes) error("zip entry too large")
                                    os.write(buf, 0, n)
                                }
                            }
                            return@use true
                        }
                        e = zis.nextEntry
                    }
                    false
                }
            } ?: false
        }.getOrDefault(false)
        if (!ok) {
            tmp.delete()
            return null
        }
        if (!commitTemp(tmp, out)) return null
        touch(out)
        registerInUse(out)
        cleanupCache(context)
        return out
    }

    /**
     * Seekable local file for viewers that need one (PdfRenderer, EPUB/Office ZipFile).
     * Content URIs are copied into the app cache (capped at 200 MB).
     */
    fun materialize(context: Context, item: ViewerItem): File? =
        materializeOnce(context, item) ?: materializeOnce(context, item)

    private fun materializeOnce(context: Context, item: ViewerItem): File? {
        item.localFile?.let { return it }
        // Once, not the retrying wrapper: materialize's own retry already covers a
        // transient failure, and nesting would multiply attempts on deterministic ones.
        if (item.isZipEntry) return extractZipEntryOnce(context, item, MAX_ZIP_EXTRACT_BYTES)
        val out = docCacheFile(context, item) ?: return null
        if (isReusable(out, item)) {
            touch(out)
            return registerInUse(out)
        }
        val dir = out.parentFile ?: return null
        dir.mkdirs()
        cleanupCache(context)
        val tmp = File(dir, out.name + ".tmp-" + Thread.currentThread().id + "-" + System.nanoTime())
        val ok = runCatching {
            context.contentResolver.openInputStream(item.uri)?.use { input ->
                tmp.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_ZIP_EXTRACT_BYTES) error("document too large")
                        os.write(buf, 0, n)
                    }
                }
            } != null
        }.getOrDefault(false)
        if (!ok) {
            tmp.delete()
            return null
        }
        if (!commitTemp(tmp, out)) return null
        touch(out)
        registerInUse(out)
        cleanupCache(context)
        return out
    }

    /**
     * Shareable URI for [item]: a FileProvider URI of the local or cached file, or the content
     * URI for a SAF document. A ZIP entry never hands out the archive URI — if its extracted
     * file is not cached anymore (or extraction failed) this returns null so the viewer can
     * show a message instead of sharing the whole archive.
     */
    fun shareUri(context: Context, item: ViewerItem, localFile: File? = null): Uri? {
        if (item.isZipEntry) {
            val file = localFile ?: cachedZipEntry(context, item) ?: return null
            return fileProviderUri(context, file)
        }
        val file = localFile ?: item.localFile
            ?: item.uri.takeIf { it.scheme == "file" }?.path?.let { File(it) }
        if (file != null) return fileProviderUri(context, file)
        return item.uri.takeIf { it.scheme == "content" }
    }

    private fun fileProviderUri(context: Context, file: File): Uri? =
        runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()

    /**
     * Evicts stale and over-cap files from the viewer cache directories (age / total-size
     * policy). Files touched within [ViewerCache.PROTECT_RECENT_MS] or listed in [keep]
     * (a viewer's currently open file) are left alone.
     */
    fun cleanupCache(context: Context, keep: Set<File> = emptySet()) {
        val effectiveKeep = keep + inUseSnapshot()
        runCatching {
            cleanupDir(File(context.cacheDir, ViewerCache.DIR_ZIP), ViewerCache.MAX_ZIP_CACHE_BYTES, effectiveKeep)
        }
        runCatching {
            cleanupDir(File(context.cacheDir, ViewerCache.DIR_DOC), ViewerCache.MAX_DOC_CACHE_BYTES, effectiveKeep)
        }
    }

    private fun cleanupDir(dir: File, maxBytes: Long, keep: Set<File>) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        val now = System.currentTimeMillis()
        val keepPaths = keep.mapTo(HashSet()) { it.absolutePath }
        val snapshot = files.map {
            ViewerCache.CacheFile(it.absolutePath, it.length(), it.lastModified())
        }
        ViewerCache.cleanupPlan(snapshot, maxBytes, now, keepPaths).forEach { path ->
            runCatching { File(path).delete() }
        }
        // Remove abandoned temp files from an interrupted extraction.
        files.filter { it.name.contains(".tmp-") && now - it.lastModified() > TEMP_MAX_AGE_MS }
            .forEach { runCatching { it.delete() } }
    }

    private fun zipCacheFile(context: Context, item: ViewerItem): File? {
        val archive = item.archiveUri?.toString() ?: return null
        val path = item.zipEntry ?: return null
        val dir = File(context.cacheDir, ViewerCache.DIR_ZIP).apply { mkdirs() }
        val key = "$archive|${item.modified}|${item.size}"
        return File(dir, ViewerCache.entryFileName(key, path))
    }

    private fun docCacheFile(context: Context, item: ViewerItem): File? {
        val dir = File(context.cacheDir, ViewerCache.DIR_DOC).apply { mkdirs() }
        val key = "${item.uri}|${item.modified}|${item.size}"
        return File(dir, ViewerCache.entryFileName(key, item.name))
    }

    private fun isReusable(file: File, item: ViewerItem): Boolean {
        if (!file.exists() || !file.isFile) return false
        if (item.size > 0 && file.length() != item.size) return false
        return true
    }

    private fun commitTemp(tmp: File, out: File): Boolean {
        val moved = runCatching {
            if (out.exists()) out.delete()
            tmp.renameTo(out)
        }.getOrDefault(false)
        if (!moved) {
            tmp.delete()
            if (!out.exists()) return false
        }
        return true
    }

    private fun touch(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }
}
