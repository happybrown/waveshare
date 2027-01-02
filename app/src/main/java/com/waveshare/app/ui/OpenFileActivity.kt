package com.waveshare.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.waveshare.app.R
import com.waveshare.app.viewer.ViewerItem
import com.waveshare.app.viewer.ViewerKind
import com.waveshare.app.viewer.ViewerLauncher
import java.io.File

/**
 * File association entry point: other apps (file managers, messengers,
 * downloads) hand a file over with ACTION_VIEW and WaveShare opens it in the
 * matching built-in viewer — or, for archives, in the file manager's archive
 * browser. This activity is exported, so everything in the intent is treated
 * as untrusted: the name is sanitized by [ViewerKind.resolveDisplayName],
 * readability is probed before routing, and size caps stay with the viewer
 * paths themselves. It is a trampoline: it always finishes after routing,
 * and shows a toast instead of a blank screen when the file cannot open.
 */
class OpenFileActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { route(intent) }
            .onFailure { toast(getString(R.string.viewer_open_failed)) }
        finish()
    }

    private fun route(intent: Intent?) {
        val uri = intent?.data
        if (uri == null) {
            toast(getString(R.string.viewer_open_no_file))
            return
        }
        // Keep the read grant usable by the viewer activity that follows.
        if (intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        val mime = intent.type?.substringBefore(';')?.trim()?.lowercase()
            ?: runCatching { contentResolver.getType(uri) }.getOrNull()
        val (displayName, size) = queryDisplayNameAndSize(uri)
        val name = ViewerKind.resolveDisplayName(displayName, uri.lastPathSegment, mime)

        val filePath = if (uri.scheme == "file") uri.path else null
        if (!isReadable(uri, filePath)) {
            toast(getString(R.string.viewer_open_failed))
            return
        }

        if (ViewerKind.isArchiveAssociation(name, mime)) {
            startActivity(
                Intent(this, FilesActivity::class.java).apply {
                    data = uri
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(FilesActivity.EXTRA_ARCHIVE_URI, uri.toString())
                    putExtra(FilesActivity.EXTRA_ARCHIVE_NAME, name)
                    putExtra(FilesActivity.EXTRA_ARCHIVE_SIZE, size)
                    putExtra(FilesActivity.EXTRA_ARCHIVE_MIME, mime)
                }
            )
            return
        }

        if (ViewerKind.kindOf(name, mime) == ViewerKind.Kind.NONE) {
            toast(getString(R.string.viewer_open_unsupported))
            return
        }
        ViewerLauncher.open(
            this,
            listOf(
                ViewerItem(
                    uri = uri,
                    name = name,
                    mime = mime,
                    size = size,
                    filePath = filePath
                )
            ),
            index = 0
        )
    }

    /** DISPLAY_NAME/SIZE from the provider cursor; both optional. */
    private fun queryDisplayNameAndSize(uri: Uri): Pair<String?, Long> {
        if (uri.scheme != "content") return null to fileSize(uri)
        return runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null to 0L
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val displayName = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    cursor.getString(nameIdx)
                } else {
                    null
                }
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    cursor.getLong(sizeIdx).coerceAtLeast(0L)
                } else {
                    0L
                }
                displayName to size
            } ?: (null to 0L)
        }.getOrDefault(null to 0L)
    }

    private fun fileSize(uri: Uri): Long =
        uri.path?.let { runCatching { File(it).length() }.getOrDefault(0L) } ?: 0L

    /**
     * Probe readability up front so a revoked grant or a vanished file ends
     * with a toast here instead of a broken viewer. Only opens and closes the
     * stream; the viewer re-opens it under its own size caps.
     */
    private fun isReadable(uri: Uri, filePath: String?): Boolean {
        if (filePath != null) {
            val file = File(filePath)
            return file.isFile && file.canRead()
        }
        return runCatching {
            contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
