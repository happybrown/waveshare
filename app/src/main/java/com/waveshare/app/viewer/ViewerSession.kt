package com.waveshare.app.viewer

import android.net.Uri
import java.io.File

/** One openable file handed to a built-in viewer. */
data class ViewerItem(
    val uri: Uri,
    val name: String,
    val mime: String?,
    val size: Long,
    val modified: Long = 0L,
    /** Entry path inside the archive when the item is listed from a ZIP. */
    val zipEntry: String? = null,
    /** URI of the archive that holds [zipEntry]. */
    val archiveUri: Uri? = null,
    /** Raw filesystem path (Download/Documents rows listed with all-files access). */
    val filePath: String? = null
) {
    val isZipEntry: Boolean get() = zipEntry != null
    val localFile: File? get() = filePath?.let { File(it) }
}

/**
 * In-memory list of the sibling items a viewer was opened with (for swipe navigation),
 * keyed by a token so a stale intent never shows another folder's files.
 */
object ViewerSession {

    @Volatile private var items: List<ViewerItem> = emptyList()

    @Volatile private var token: Long = 0L

    @Synchronized
    fun set(list: List<ViewerItem>): Long {
        items = list
        token += 1
        return token
    }

    fun itemsFor(token: Long): List<ViewerItem> = if (token == this.token) items else emptyList()
}
