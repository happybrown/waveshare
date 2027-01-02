package com.waveshare.app.util

import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Data-loss guards for the file manager's copy / paste / trash paths.
 *
 * Pure `java.io.File` logic (no Android types) so every rule is unit-tested on the JVM:
 *  - canonical-path overlap checks, so an overwrite paste can never delete its own source
 *    (same folder, target inside the source, or the source inside the target) — including
 *    through symlinks, which a plain `absolutePath` prefix test misses;
 *  - a verified local copy: an unreadable folder (`listFiles() == null`), a failed
 *    `mkdirs()`, a short write, or a copied tree whose file count / byte total differs from
 *    the source all report failure, so callers must not delete the original;
 *  - SAF document-id mapping for the common ExternalStorageProvider ids, so SAF sources and
 *    targets get the same overlap check where the underlying path is knowable;
 *  - collision-free trash ids (UUID, regenerated while the target already exists).
 */
object LocalCopyGuard {

    /** File/dir counts and total bytes of a tree; used to verify a copy before deleting the source. */
    data class TreeStats(val fileCount: Int, val dirCount: Int, val totalBytes: Long) {
        operator fun plus(other: TreeStats): TreeStats = TreeStats(
            fileCount + other.fileCount,
            dirCount + other.dirCount,
            totalBytes + other.totalBytes
        )
    }

    /**
     * Canonical path (symlinks, `.` and `..` resolved). Falls back to the normalized absolute
     * path when canonicalization fails, so the overlap checks still compare like with like.
     */
    fun canonicalPath(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absoluteFile.normalize().path }

    /** True when [child] is [parent] itself or lives inside it (segment-boundary aware). */
    fun isSameOrInside(parent: File, child: File): Boolean {
        val parentPath = canonicalPath(parent)
        val childPath = canonicalPath(child)
        val prefix = if (parentPath.endsWith(File.separator)) {
            parentPath
        } else {
            parentPath + File.separator
        }
        return childPath == parentPath || childPath.startsWith(prefix)
    }

    /**
     * True when copying [source] onto [target] (or deleting [target] first for an overwrite)
     * could touch the source: they are the same path, the target is inside the source, or the
     * source is inside the target. Such a paste must be refused before anything is deleted.
     */
    fun overlaps(source: File, target: File): Boolean {
        if (isSameOrInside(source, target) || isSameOrInside(target, source)) return true
        // Hard links / bind mounts: different canonical paths, same underlying file.
        // Truncating the target would empty the source before it is read.
        return source.exists() && target.exists() &&
            runCatching { Files.isSameFile(source.toPath(), target.toPath()) }
                .getOrDefault(false)
    }

    /**
     * Stats of [file]'s tree, or null when it cannot be fully read: the path does not exist or
     * a folder listing fails (`listFiles() == null` — permission denied, I/O error, ...).
     * A symlink cycle also yields null instead of recursing forever.
     */
    fun treeStats(file: File): TreeStats? = treeStats(file, emptySet())

    private fun treeStats(file: File, ancestors: Set<String>): TreeStats? {
        if (!file.exists()) return null
        if (!file.isDirectory) return TreeStats(fileCount = 1, dirCount = 0, totalBytes = file.length())
        val self = canonicalPath(file)
        if (self in ancestors) return null
        val children = file.listFiles() ?: return null
        var stats = TreeStats(fileCount = 0, dirCount = 1, totalBytes = 0L)
        for (child in children) {
            stats += treeStats(child, ancestors + self) ?: return null
        }
        return stats
    }

    /**
     * True only when [target] is a faithful copy of [source]: same structure (names, files vs
     * folders), same file count, same total bytes, and every file the same length. Any
     * unreadable folder on either side fails the check.
     */
    fun verifyCopy(source: File, target: File): Boolean {
        val sourceStats = treeStats(source) ?: return false
        val targetStats = treeStats(target) ?: return false
        if (sourceStats != targetStats) return false
        return verifyTree(source, target, emptySet())
    }

    private fun verifyTree(source: File, target: File, ancestors: Set<String>): Boolean {
        if (!source.exists() || !target.exists()) return false
        if (source.isDirectory != target.isDirectory) return false
        if (!source.isDirectory) return source.length() == target.length()
        val self = canonicalPath(source)
        if (self in ancestors) return false
        val sourceChildren = source.listFiles() ?: return false
        val targetChildren = target.listFiles() ?: return false
        val targetByName = targetChildren.associateBy { it.name }
        if (targetByName.size != targetChildren.size) return false
        if (sourceChildren.map { it.name }.toSet() != targetByName.keys) return false
        return sourceChildren.all { child ->
            verifyTree(child, targetByName.getValue(child.name), ancestors + self)
        }
    }

    /**
     * Copies [source] to [target] and returns true only for a verified copy (see [verifyCopy]).
     * Refuses overlapping source/target paths, unreadable folders, and failed folder creation.
     * Callers that delete the original afterwards (cut-paste, trash, restore) must gate that
     * deletion on this returning true.
     */
    fun copyLocal(source: File, target: File): Boolean {
        if (!source.exists() || overlaps(source, target)) return false
        return copyLocalChecked(source, target, emptySet()) && verifyCopy(source, target)
    }

    private fun copyLocalChecked(source: File, target: File, ancestors: Set<String>): Boolean {
        if (source.isDirectory) {
            val self = canonicalPath(source)
            if (self in ancestors) return false
            // Snapshot before creating the target folder; a null listing is a failure, never
            // "an empty folder copied fine" (that is how a cut-paste used to eat a folder).
            val children = source.listFiles() ?: return false
            if (!ensureDirectory(target)) return false
            return children.all { child ->
                copyLocalChecked(child, File(target, child.name), ancestors + self)
            }
        }
        if (target.isDirectory) return false
        target.parentFile?.let { if (!ensureDirectory(it)) return false }
        val expectedBytes = source.length()
        val copiedBytes = runCatching {
            source.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }.getOrNull() ?: return false
        return copiedBytes == expectedBytes && target.length() == expectedBytes
    }

    /** True when [dir] exists as a folder afterwards; a failed `mkdirs()` is not ignored. */
    private fun ensureDirectory(dir: File): Boolean =
        dir.isDirectory || (dir.mkdirs() && dir.isDirectory)

    /**
     * Best-effort local path for an ExternalStorageProvider document id, or null when the id
     * does not name a knowable path (other providers, `msf:` downloads, ...). Handles
     * `primary:<relative>` under [externalStorageRoot], `<volume-uuid>:<relative>` under
     * `/storage/<volume-uuid>`, and `raw:<absolute path>`.
     */
    fun safDocumentIdToLocalFile(documentId: String?, externalStorageRoot: File): File? {
        val id = documentId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (id.startsWith("raw:")) {
            val path = id.removePrefix("raw:")
            return path.takeIf { it.startsWith("/") }?.let { File(it) }
        }
        val colon = id.indexOf(':')
        if (colon <= 0) return null
        val volume = id.substring(0, colon)
        val relative = id.substring(colon + 1).trim('/')
        val root = when {
            volume.equals("primary", ignoreCase = true) -> externalStorageRoot
            // Removable-volume ids look like "1234-ABCD"; anything else is not a volume we know.
            volume.matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) -> File("/storage", volume)
            else -> return null
        }
        return if (relative.isEmpty()) root else File(root, relative)
    }

    /** Document id a child named [name] would get inside the SAF folder [destDocumentId]. */
    fun safTargetDocumentId(destDocumentId: String?, name: String): String? {
        val dest = destDocumentId?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        if (name.isEmpty() || name.contains('/')) return null
        return "$dest/$name"
    }

    /**
     * True when two SAF document ids name the same document or one contains the other.
     * Only meaningful for ids from the same provider/authority; callers check that first.
     */
    fun documentIdsOverlap(firstId: String?, secondId: String?): Boolean =
        SafUriRules.isSameOrDescendantId(firstId, secondId) ||
            SafUriRules.isSameOrDescendantId(secondId, firstId)

    /**
     * A fresh UUID id that [exists] does not already claim (an existing trash folder or a
     * metadata entry). Regenerates on collision instead of reusing — and overwriting — the
     * previous item's data.
     */
    fun newUniqueId(
        exists: (String) -> Boolean,
        generate: () -> String = { UUID.randomUUID().toString() }
    ): String {
        var id = generate()
        while (exists(id)) id = generate()
        return id
    }
}
