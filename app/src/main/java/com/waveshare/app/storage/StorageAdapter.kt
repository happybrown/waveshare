package com.waveshare.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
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
     * Checks free bytes on the volume that actually receives the data before accepting a
     * transfer. Incoming bytes are staged as `.part` in app-private `filesDir` and, once
     * verified, copied to the final destination (SAF folder / Download fallback), so the
     * payload can briefly exist twice: the check asks for 2× the total plus a safety margin.
     * (It used to measure the public Download directory instead of the staging volume.)
     */
    fun hasEnoughInternalSpace(requiredBytes: Long, safetyMarginBytes: Long = DEFAULT_SAFETY_MARGIN_BYTES): Boolean {
        return runCatching {
            hasEnoughSpaceForReceive(availableInternalBytes(), requiredBytes, safetyMarginBytes)
        }.getOrDefault(false)
    }

    /** Free bytes on the staging (filesDir) volume; 0 when it cannot be read. */
    fun availableInternalBytes(): Long = runCatching {
        StatFs(context.filesDir.absolutePath).availableBytes
    }.getOrDefault(0L)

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
            // Never delete here: the caller replaces the target only after the
            // incoming file is verified (.part atomic commit), so a failed
            // transfer cannot destroy the existing file.
            CollisionPolicy.OVERWRITE -> safeName
            CollisionPolicy.SKIP -> null
            CollisionPolicy.AUTO_RENAME -> {
                val dot = safeName.lastIndexOf('.')
                val stem = if (dot > 0) safeName.substring(0, dot) else safeName
                val ext = if (dot > 0) safeName.substring(dot) else ""
                var idx = 1
                while (idx < 999 && dir.findFile("$stem ($idx)$ext") != null) {
                    idx++
                }
                if (idx >= 999) null else "$stem ($idx)$ext"
            }
        }
    }

    companion object {
        const val DEFAULT_SAFETY_MARGIN_BYTES = 32L * 1024 * 1024

        /**
         * Free space needed to receive [totalBytes]: room for the staged `.part` plus the
         * verified copy written to the destination at commit time (2×), plus the margin.
         */
        fun requiredSpaceForReceive(
            totalBytes: Long,
            safetyMarginBytes: Long = DEFAULT_SAFETY_MARGIN_BYTES
        ): Long = when {
            totalBytes < 0L -> Long.MAX_VALUE
            totalBytes > (Long.MAX_VALUE - safetyMarginBytes) / 2 -> Long.MAX_VALUE
            else -> totalBytes * 2 + safetyMarginBytes
        }

        /** Pure decision used by [hasEnoughInternalSpace]; unit-testable without a device. */
        fun hasEnoughSpaceForReceive(
            availableBytes: Long,
            totalBytes: Long,
            safetyMarginBytes: Long = DEFAULT_SAFETY_MARGIN_BYTES
        ): Boolean {
            if (totalBytes < 0L) return false
            return availableBytes >= requiredSpaceForReceive(totalBytes, safetyMarginBytes)
        }
    }
}
