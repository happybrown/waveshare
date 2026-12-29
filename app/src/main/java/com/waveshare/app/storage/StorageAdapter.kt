package com.waveshare.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import androidx.documentfile.provider.DocumentFile
import com.waveshare.app.protocol.FrameCodec

enum class CollisionPolicy {
    AUTO_RENAME,
    OVERWRITE,
    SKIP
}

/**
 * Storage abstraction covering SAF (API 22~35) + legacy fallback (Tab A6 API 22~28).
 */
class StorageAdapter(private val context: Context) {

    fun persistTreePermission(treeUri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(treeUri, flags)
    }

    /**
     * Checks free bytes on internal/default storage before accepting large files.
     */
    fun hasEnoughInternalSpace(requiredBytes: Long, safetyMarginBytes: Long = 32L * 1024 * 1024): Boolean {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val stat = StatFs(dir.absolutePath)
        return stat.availableBytes >= requiredBytes + safetyMarginBytes
    }

    /**
     * Resolves a unique target filename inside a SAF folder according to collision policy.
     */
    fun resolveTargetName(
        treeUri: Uri,
        rawName: String,
        policy: CollisionPolicy = CollisionPolicy.AUTO_RENAME
    ): String? {
        val safeName = FrameCodec.sanitizeFileName(rawName)
        val dir = DocumentFile.fromTreeUri(context, treeUri) ?: return safeName
        val existing = dir.findFile(safeName) ?: return safeName

        return when (policy) {
            CollisionPolicy.OVERWRITE -> {
                existing.delete()
                safeName
            }
            CollisionPolicy.SKIP -> null
            CollisionPolicy.AUTO_RENAME -> {
                val dot = safeName.lastIndexOf('.')
                val stem = if (dot > 0) safeName.substring(0, dot) else safeName
                val ext = if (dot > 0) safeName.substring(dot) else ""
                var idx = 1
                while (dir.findFile("$stem ($idx)$ext") != null && idx < 999) {
                    idx++
                }
                "$stem ($idx)$ext"
            }
        }
    }
}
