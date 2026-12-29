package com.waveshare.app.util

import android.os.Environment
import java.io.File

/** A raw filesystem entry found by [LocalFiles]; converted to UI rows by the activities. */
data class LocalFileItem(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modified: Long
)

/**
 * Direct filesystem scanning for Android 11+ "all files access".
 *
 * MediaStore never lists non-media files (PDF, HWP, DOCX, ZIP, APK …) written
 * by other apps into Download/ or Documents/ on scoped storage, so once the
 * user grants MANAGE_EXTERNAL_STORAGE these helpers read the public folders
 * with java.io.File, capped by [FileScanRules.MAX_DEPTH] / [FileScanRules.MAX_FILES].
 */
object LocalFiles {

    @Suppress("DEPRECATION")
    fun downloadDirectory(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    @Suppress("DEPRECATION")
    fun documentsDirectory(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)

    @Suppress("DEPRECATION")
    fun externalRoot(): File = Environment.getExternalStorageDirectory()

    private fun itemOf(file: File): LocalFileItem = LocalFileItem(
        path = file.absolutePath,
        name = file.name,
        isDirectory = file.isDirectory,
        size = if (file.isDirectory) 0L else file.length(),
        modified = file.lastModified()
    )

    /** Direct children of [dir] (hidden entries filtered unless [showHidden]). */
    fun listDirectory(dir: File, showHidden: Boolean = false): List<LocalFileItem> {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()
        return children
            .filter { FileScanRules.shouldIncludeFile(it.name, showHidden) }
            .map { itemOf(it) }
    }

    /**
     * Scan roots for the 문서 category: Download/, Documents/ and every
     * top-level user folder (Android/ and hidden dot-folders are skipped).
     */
    fun documentRoots(): List<File> {
        val roots = ArrayList<File>()
        val download = downloadDirectory()
        val documents = documentsDirectory()
        if (download.isDirectory) roots.add(download)
        if (documents.isDirectory) roots.add(documents)
        val topLevel = runCatching { externalRoot().listFiles() }.getOrNull().orEmpty()
        for (child in topLevel) {
            if (!child.isDirectory) continue
            val name = child.name
            if (name.equals("Android", ignoreCase = true)) continue
            if (FileNames.isHiddenName(name)) continue
            if (child.absolutePath == download.absolutePath) continue
            if (child.absolutePath == documents.absolutePath) continue
            roots.add(child)
        }
        return roots
    }

    /** Recursively collect every document-category file under the scan roots. */
    fun scanDocuments(
        showHidden: Boolean,
        maxDepth: Int = FileScanRules.MAX_DEPTH,
        maxFiles: Int = FileScanRules.MAX_FILES
    ): List<LocalFileItem> {
        val out = ArrayList<LocalFileItem>()
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || out.size >= maxFiles) return
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return
            for (child in children) {
                if (out.size >= maxFiles) return
                val name = child.name
                if (child.isDirectory) {
                    if (FileScanRules.shouldSkipDirectory(name, depth, showHidden)) continue
                    walk(child, depth + 1)
                } else {
                    if (!FileScanRules.shouldIncludeFile(name, showHidden)) continue
                    if (FileScanRules.isDocumentName(name)) out.add(itemOf(child))
                }
            }
        }
        for (root in documentRoots()) {
            if (out.size >= maxFiles) break
            walk(root, 0)
        }
        return out
    }

    /** Recent files inside Download/ and Documents/ modified at or after [sinceMillis]. */
    fun scanRecent(
        showHidden: Boolean,
        sinceMillis: Long,
        maxFiles: Int = FileScanRules.MAX_FILES,
        maxDepth: Int = 3
    ): List<LocalFileItem> {
        val out = ArrayList<LocalFileItem>()
        val roots = listOf(downloadDirectory(), documentsDirectory()).filter { it.isDirectory }
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || out.size >= maxFiles) return
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return
            for (child in children) {
                if (out.size >= maxFiles) return
                val name = child.name
                if (!FileScanRules.shouldIncludeFile(name, showHidden)) continue
                if (child.isDirectory) {
                    if (FileScanRules.shouldSkipDirectory(name, depth, showHidden)) continue
                    walk(child, depth + 1)
                } else if (child.lastModified() >= sinceMillis) {
                    out.add(itemOf(child))
                }
            }
        }
        for (root in roots) walk(root, 0)
        return out
    }

    /** Fast capped count of files under Download/ (recursive, hidden skipped unless [showHidden]). */
    fun countDownloadFiles(
        maxFiles: Int = FileScanRules.MAX_FILES,
        showHidden: Boolean = false
    ): Int {
        val dir = downloadDirectory()
        if (!dir.isDirectory) return 0
        var count = 0
        fun walk(current: File) {
            val children = runCatching { current.listFiles() }.getOrNull() ?: return
            for (child in children) {
                if (count >= maxFiles) return
                if (child.isDirectory) {
                    if (FileScanRules.shouldSkipDirectory(child.name, 1, showHidden)) continue
                    walk(child)
                } else if (FileScanRules.shouldIncludeFile(child.name, showHidden)) {
                    count++
                }
            }
        }
        walk(dir)
        return count
    }

    /** Count of document-category files across the document scan roots. */
    fun countDocumentFiles(showHidden: Boolean = false): Int =
        scanDocuments(showHidden, FileScanRules.MAX_DEPTH, FileScanRules.MAX_FILES).size

    /** Count of Download/Documents files modified at or after [sinceMillis]. */
    fun countRecentFiles(sinceMillis: Long, showHidden: Boolean = false): Int =
        scanRecent(showHidden, sinceMillis, FileScanRules.MAX_FILES, 3).size
}
