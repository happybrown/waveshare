package com.waveshare.app.viewer

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Opens any [ViewerItem] as a stream or a seekable local file.
 * ZIP entries are extracted to the app cache (capped) because PdfRenderer and ExoPlayer
 * need a seekable source, and SAF providers do not always give one.
 */
object ViewerSource {

    const val MAX_ZIP_EXTRACT_BYTES = 200L * 1024 * 1024

    fun openStream(context: Context, item: ViewerItem): InputStream? {
        item.localFile?.let { f -> return runCatching { f.inputStream() }.getOrNull() }
        return runCatching { context.contentResolver.openInputStream(item.uri) }.getOrNull()
    }

    /** Local file for [item] when it already is one, otherwise extracts a ZIP entry into the cache. */
    fun resolveLocal(context: Context, item: ViewerItem): File? {
        item.localFile?.let { return it }
        if (item.isZipEntry) return extractZipEntry(context, item)
        return null
    }

    fun extractZipEntry(
        context: Context,
        item: ViewerItem,
        maxBytes: Long = MAX_ZIP_EXTRACT_BYTES
    ): File? {
        val archive = item.archiveUri ?: return null
        val path = item.zipEntry ?: return null
        val dir = File(context.cacheDir, "viewer-zip").apply { mkdirs() }
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        val out = File(dir, item.name.replace('/', '_').take(80).ifEmpty { "entry" })
        val ok = runCatching {
            context.contentResolver.openInputStream(archive)?.use { raw ->
                ZipInputStream(raw.buffered()).use { zis ->
                    var e = zis.nextEntry
                    while (e != null) {
                        if (e.name == path && !e.isDirectory) {
                            var total = 0L
                            out.outputStream().use { os ->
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
        if (!ok) out.delete()
        return if (ok) out else null
    }

    /**
     * Seekable local file for viewers that need one (PdfRenderer, EPUB/Office ZipFile).
     * Content URIs are copied into the app cache (capped at 200 MB).
     */
    fun materialize(context: Context, item: ViewerItem): File? {
        item.localFile?.let { return it }
        if (item.isZipEntry) return extractZipEntry(context, item)
        val dir = File(context.cacheDir, "viewer-doc").apply { mkdirs() }
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        val out = File(dir, item.name.replace('/', '_').take(80).ifEmpty { "document" })
        val ok = runCatching {
            context.contentResolver.openInputStream(item.uri)?.use { input ->
                out.outputStream().use { os ->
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
        if (!ok) out.delete()
        return if (ok) out else null
    }

    /** Deletes extracted ZIP previews (called when a viewer finishes). */
    fun cleanupCache(context: Context) {
        runCatching {
            val dir = File(context.cacheDir, "viewer-zip")
            if (dir.exists()) dir.listFiles()?.forEach { it.delete() }
        }
    }
}
