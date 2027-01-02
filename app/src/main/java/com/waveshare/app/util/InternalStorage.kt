package com.waveshare.app.util

import java.io.File

/** Why a folder listing came back empty, so the UI can show a friendly reason instead of "empty". */
enum class DirListingProblem { NONE, PERMISSION_DENIED, RESTRICTED, MISSING, UNAVAILABLE, UNREADABLE }

/**
 * Pure navigation and access rules for the 내부 저장소 (internal storage) browser.
 *
 * 내부 저장소 starts at the shared-storage root (`/storage/emulated/0`, the parent of
 * `Download`) and walks down with the same raw-filesystem stack the Download category
 * already uses. These helpers are Android-free so the boundary rules are unit-tested:
 *  - the root itself is the bottom of the stack (back there returns to the caller);
 *  - only folders inside the root are reachable relative segments (no `..` escape);
 *  - Android 11+ blocks `Android/data` and `Android/obb` even with all-files access,
 *    so those folders report a clear "restricted" reason instead of an empty folder.
 */
object InternalStorage {

    /** Category key for internal storage browsing (mirrors "download"/"document"). */
    const val CATEGORY = "internal"

    /** Categories whose raw-filesystem stack starts with its root folder already pushed. */
    fun isRootSeededCategory(category: String): Boolean =
        category == "download" || category == CATEGORY

    /**
     * Path segments of [dir] relative to [root], or null when [dir] is outside [root].
     * Empty list means [dir] is the root itself. `..` is normalized before the containment
     * check, so an escaped path never looks like a child of the root.
     */
    fun relativeSegments(root: File, dir: File): List<String>? {
        val rootPath = root.absoluteFile.normalize().path.trimEnd(File.separatorChar)
        val dirPath = dir.absoluteFile.normalize().path.trimEnd(File.separatorChar)
        if (dirPath == rootPath) return emptyList()
        val prefix = rootPath + File.separator
        if (!dirPath.startsWith(prefix)) return null
        return dirPath.removePrefix(prefix)
            .split(File.separatorChar)
            .filter { it.isNotEmpty() }
    }

    /**
     * True when Android 11+ (API 30) refuses to list [dir]: the `Android/data` and
     * `Android/obb` trees are blocked by the platform even with MANAGE_EXTERNAL_STORAGE.
     * On Android 10 and older these folders are ordinary readable directories.
     */
    fun isRestrictedDirectory(dir: File, root: File, sdkInt: Int): Boolean {
        if (sdkInt < 30) return false
        val segments = relativeSegments(root, dir) ?: return false
        if (segments.size < 2) return false
        if (!segments[0].equals("Android", ignoreCase = true)) return false
        val second = segments[1]
        return second.equals("data", ignoreCase = true) || second.equals("obb", ignoreCase = true)
    }

    /**
     * Classifies a failed (or prohibited) directory listing into a user-facing reason.
     * [hasPermission] is the app's storage access (runtime permission below API 30,
     * MANAGE_EXTERNAL_STORAGE above); [storageMounted] is whether shared storage is mounted.
     */
    fun diagnoseListingFailure(
        dir: File,
        root: File,
        sdkInt: Int,
        hasPermission: Boolean,
        storageMounted: Boolean,
        dirExists: Boolean
    ): DirListingProblem {
        if (!storageMounted) return DirListingProblem.UNAVAILABLE
        if (!hasPermission) return DirListingProblem.PERMISSION_DENIED
        if (isRestrictedDirectory(dir, root, sdkInt)) return DirListingProblem.RESTRICTED
        if (!dirExists) return DirListingProblem.MISSING
        return DirListingProblem.UNREADABLE
    }
}
