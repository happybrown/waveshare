package com.waveshare.app.viewer

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.waveshare.app.ui.FilesActivity
import com.waveshare.app.ui.viewer.ApkInfoActivity
import com.waveshare.app.ui.viewer.BookViewerActivity
import com.waveshare.app.ui.viewer.FontViewerActivity
import com.waveshare.app.ui.viewer.HtmlViewerActivity
import com.waveshare.app.ui.viewer.HexViewerActivity
import com.waveshare.app.ui.viewer.ImageViewerActivity
import com.waveshare.app.ui.viewer.MediaViewerActivity
import com.waveshare.app.ui.viewer.PdfViewerActivity
import com.waveshare.app.ui.viewer.TextViewerActivity

/**
 * Single entry point for the built-in viewers. Turns FilesActivity rows into a [ViewerSession]
 * and starts the right viewer Activity; returns false when the file type has no viewer yet
 * (callers keep their previous behaviour).
 */
object ViewerLauncher {

    const val EXTRA_TOKEN = "viewer_token"
    const val EXTRA_INDEX = "viewer_index"
    const val EXTRA_URI = "viewer_uri"
    const val EXTRA_NAME = "viewer_name"
    const val EXTRA_MIME = "viewer_mime"
    const val EXTRA_SIZE = "viewer_size"
    const val EXTRA_MODIFIED = "viewer_modified"
    const val EXTRA_ZIP_ENTRY = "viewer_zip_entry"
    const val EXTRA_ARCHIVE_URI = "viewer_archive_uri"
    const val EXTRA_FILE_PATH = "viewer_file_path"

    fun fromEntries(
        context: Context,
        entries: List<FilesActivity.Entry>,
        target: FilesActivity.Entry,
        archiveUri: Uri? = null,
        archiveName: String? = null
    ): Boolean {
        // Archive entries are only readable from ZIP-based archives; tar/tar.gz/gz fall back to
        // the file manager's existing handling instead of opening a broken viewer.
        if (target.zipEntry != null && archiveUri == null) return false
        if (!ViewerKind.canViewArchiveEntry(target.name, target.mime, target.zipEntry, archiveName)) return false
        val kind = ViewerKind.kindOf(target.name, target.mime)
        val items = entries
            .filter { !it.isDirectory && ViewerKind.kindOf(it.name, it.mime) == kind }
            .map { it.toViewerItem(archiveUri) }
        val single = target.toViewerItem(archiveUri)
        val list = items.ifEmpty { listOf(single) }
        val index = list.indexOfFirst { it.uri == single.uri && it.zipEntry == single.zipEntry }.coerceAtLeast(0)
        open(context, list, index)
        return true
    }

    fun open(context: Context, items: List<ViewerItem>, index: Int) {
        if (items.isEmpty()) return
        val i = index.coerceIn(0, items.lastIndex)
        val item = items[i]
        val ext = ViewerKind.extensionOf(item.name)
        val target = when (ViewerKind.kindOf(item.name, item.mime)) {
            ViewerKind.Kind.IMAGE -> ImageViewerActivity::class.java
            ViewerKind.Kind.TEXT -> if (ext == "html" || ext == "htm") HtmlViewerActivity::class.java else TextViewerActivity::class.java
            ViewerKind.Kind.FONT -> FontViewerActivity::class.java
            ViewerKind.Kind.APK -> ApkInfoActivity::class.java
            ViewerKind.Kind.HEX -> HexViewerActivity::class.java
            ViewerKind.Kind.PDF -> PdfViewerActivity::class.java
            ViewerKind.Kind.EPUB, ViewerKind.Kind.OFFICE -> BookViewerActivity::class.java
            ViewerKind.Kind.VIDEO, ViewerKind.Kind.AUDIO -> MediaViewerActivity::class.java
            else -> return
        }
        // Housekeeping: drop day-old / over-cap cache files. Recently touched files (including
        // anything another open viewer is still showing) are protected by the cache policy.
        runCatching { ViewerSource.cleanupCache(context.applicationContext) }
        val token = ViewerSession.set(items)
        val intent = Intent(context, target).apply {
            // Carry the item URI as intent data with a read grant so a file
            // handed over by another app (file association) stays readable in
            // the viewer activity even after the trampoline activity finishes.
            data = item.uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(EXTRA_TOKEN, token)
            putExtra(EXTRA_INDEX, i)
            putExtra(EXTRA_URI, item.uri.toString())
            putExtra(EXTRA_NAME, item.name)
            putExtra(EXTRA_MIME, item.mime)
            putExtra(EXTRA_SIZE, item.size)
            putExtra(EXTRA_MODIFIED, item.modified)
            putExtra(EXTRA_ZIP_ENTRY, item.zipEntry)
            putExtra(EXTRA_ARCHIVE_URI, item.archiveUri?.toString())
            putExtra(EXTRA_FILE_PATH, item.filePath)
        }
        context.startActivity(intent)
    }

    private fun FilesActivity.Entry.toViewerItem(archiveUri: Uri?): ViewerItem = ViewerItem(
        uri = uri,
        name = name,
        mime = mime,
        size = size,
        modified = modified,
        zipEntry = zipEntry,
        archiveUri = if (zipEntry != null) archiveUri else null,
        filePath = file?.absolutePath
    )
}
