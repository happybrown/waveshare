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
 *  - bounded one-to-one child matching for SAF copy verification (exact names confirmed
 *    first, renamed files matched by length counts, renamed folders tried only within a
 *    small failed-candidate budget), so a folder full of same-size entries cannot turn
 *    verification into a combinatorial search;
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

    // ---- Bounded child matching for SAF copy verification ----
    //
    // A provider may rename what it creates (e.g. appending an extension for the MIME
    // type), so verification cannot demand identical names everywhere. But trying every
    // same-size candidate recursively is a combinatorial search: in a folder with many
    // look-alike subtrees, each failed candidate re-scans a whole subtree, and nested
    // folders multiply that work. The rules below keep verification linear-ish instead:
    //  1. children whose names match exactly are paired up front (hash map, duplicates in
    //     listing order) and confirmed as-is — no alternative candidate is ever tried for
    //     them, so an exact-name mismatch fails the check instead of searching around it;
    //  2. only the leftovers (renamed children) are matched loosely: files by length
    //     counts in O(k), folders by a cheap signature bucket plus recursive verification
    //     of at most [MAX_RENAMED_ATTEMPTS_PER_SOURCE] candidates each;
    //  3. failed folder candidates share one budget for the whole verification
    //     ([VerifyBudget]), because a failure is what re-scans a subtree wastefully — a
    //     success consumes its target, so successful scans stay disjoint. Exhausting the
    //     budget fails the check (the copy is "not verified", so callers keep the
    //     original) rather than searching on;
    //  4. recursion stops at [MAX_VERIFY_DEPTH], so a pathologically deep tree — or a
    //     provider returning an ancestor as a child — cannot overflow the stack.

    /** Deepest tree level copy verification recurses to; deeper fails the check safely. */
    const val MAX_VERIFY_DEPTH = 256

    /** Renamed-folder candidates tried for one source folder before giving up. */
    const val MAX_RENAMED_ATTEMPTS_PER_SOURCE = 8

    /** Failed renamed-folder candidates allowed across one whole verification. */
    const val MAX_FAILED_RENAMED_CANDIDATES = 32

    /**
     * Shared budget of failed renamed-folder candidate trials for one verification.
     * Each failure may have re-scanned a subtree, so bounding failures bounds the wasted
     * work at O(budget × tree size) with a constant budget — i.e. linear in the tree.
     */
    class VerifyBudget(
        private val maxFailedCandidates: Int = MAX_FAILED_RENAMED_CANDIDATES
    ) {
        private var failedCandidates = 0

        /** Records one failed candidate trial; false when the budget is now exhausted. */
        fun recordFailedCandidate(): Boolean {
            failedCandidates++
            return failedCandidates <= maxFailedCandidates
        }
    }

    /** Exact-name child pairing: confirmed [pairs] plus the unmatched leftover indices. */
    data class NamePairing(
        val pairs: List<Pair<Int, Int>>,
        val remainingSource: List<Int>,
        val remainingTarget: List<Int>
    )

    /**
     * Pairs source/target children whose names match exactly, in O(k) via a hash map.
     * Duplicate names pair in listing order; a null name never pairs exactly (it is left
     * for the renamed-child matching). Exact pairs are final — callers verify them as-is
     * and fail on mismatch instead of trying other candidates.
     */
    fun pairExactNames(sourceNames: List<String?>, targetNames: List<String?>): NamePairing {
        val targetQueues = HashMap<String, ArrayDeque<Int>>()
        targetNames.forEachIndexed { index, name ->
            if (name != null) targetQueues.getOrPut(name) { ArrayDeque() }.addLast(index)
        }
        val pairs = mutableListOf<Pair<Int, Int>>()
        val remainingSource = mutableListOf<Int>()
        val usedTarget = BooleanArray(targetNames.size)
        sourceNames.forEachIndexed { index, name ->
            val queue = name?.let { targetQueues[it] }
            if (queue != null && queue.isNotEmpty()) {
                val targetIndex = queue.removeFirst()
                usedTarget[targetIndex] = true
                pairs += index to targetIndex
            } else {
                remainingSource += index
            }
        }
        val remainingTarget = targetNames.indices.filter { !usedTarget[it] }
        return NamePairing(pairs, remainingSource, remainingTarget)
    }

    /**
     * True when renamed files can be matched one-to-one by length, in O(k) via length
     * counts. A null length means "provider did not report one" and matches any length;
     * known lengths are matched first (exact target preferred over an unknown-length
     * target), which is optimal: an unknown-length source can take whatever remains.
     */
    fun renamedFilesMatch(sourceLengths: List<Long?>, targetLengths: List<Long?>): Boolean {
        if (sourceLengths.size != targetLengths.size) return false
        val targetKnownCounts = HashMap<Long, Int>()
        var targetUnknown = 0
        for (length in targetLengths) {
            if (length == null) targetUnknown++
            else targetKnownCounts[length] = (targetKnownCounts[length] ?: 0) + 1
        }
        for (length in sourceLengths) {
            if (length == null) continue // matched against whatever target remains
            val exactCount = targetKnownCounts[length] ?: 0
            when {
                exactCount > 0 -> targetKnownCounts[length] = exactCount - 1
                targetUnknown > 0 -> targetUnknown--
                else -> return false
            }
        }
        // Totals are equal and every known-length source consumed one target, so the
        // remaining targets exactly cover the unknown-length sources.
        return true
    }

    /**
     * Matches renamed folders one-to-one with bounded candidate trials. Targets are
     * bucketed by a cheap [targetSignature] (e.g. child count) computed once each, the
     * most constrained sources (smallest bucket) go first, and each source tries at most
     * [MAX_RENAMED_ATTEMPTS_PER_SOURCE] candidates from its bucket. A successful trial
     * consumes its target; a failed trial is charged to [budget], and exhausting the
     * budget fails the whole match instead of searching further. Giving up is always
     * safe for callers: the copy counts as unverified and the original is kept.
     */
    fun <S, T> matchRenamedDirectories(
        sources: List<S>,
        targets: List<T>,
        sourceSignature: (S) -> Int,
        targetSignature: (T) -> Int,
        budget: VerifyBudget,
        verify: (S, T) -> Boolean
    ): Boolean {
        if (sources.size != targets.size) return false
        if (sources.isEmpty()) return true
        val buckets = HashMap<Int, java.util.LinkedList<T>>()
        for (target in targets) {
            buckets.getOrPut(targetSignature(target)) { java.util.LinkedList() }.add(target)
        }
        // Most constrained first: a source with few same-signature candidates should not
        // lose its only match to a source that had many alternatives.
        val orderedSources = sources
            .map { source -> source to sourceSignature(source) }
            .sortedBy { (_, signature) -> buckets[signature]?.size ?: 0 }
        for ((source, signature) in orderedSources) {
            val bucket = buckets[signature] ?: return false
            var attempts = 0
            var matched = false
            val iterator = bucket.iterator()
            while (iterator.hasNext() && attempts < MAX_RENAMED_ATTEMPTS_PER_SOURCE) {
                val candidate = iterator.next()
                attempts++
                if (verify(source, candidate)) {
                    iterator.remove()
                    matched = true
                    break
                }
                if (!budget.recordFailedCandidate()) return false
            }
            if (!matched) return false
        }
        return true
    }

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

    /** Deepest folder level a recursive copy/compress/delete walks before refusing. */
    const val MAX_COPY_DEPTH = 64

    /** Most items one recursive copy/compress operation touches before refusing. */
    const val MAX_COPY_ITEMS = 100_000

    /**
     * Shared item/depth budget for one recursive operation. Providers with opaque
     * document ids (Google Drive etc.) cannot be overlap-checked by path, so a folder
     * pasted into its own descendant would otherwise be rediscovered forever; the
     * budget turns that into a bounded failure with the original untouched. A normal
     * deep tree (depth <= [MAX_COPY_DEPTH]) is unaffected.
     */
    class CopyBudget(
        private val maxItems: Int = MAX_COPY_ITEMS,
        private val maxDepth: Int = MAX_COPY_DEPTH
    ) {
        private var items = 0

        /** Records one item at [depth]; false when depth or item budget is exhausted. */
        fun tryEnter(depth: Int): Boolean {
            if (depth > maxDepth) return false
            items++
            return items <= maxItems
        }
    }

    /**
     * Atomically reserves a fresh file in [dir] named [safeName] (or `name (1).ext`,
     * `name (2).ext`, ...), creating it empty so a concurrent session cannot pick the
     * same destination. Returns null when every candidate up to (998) is taken —
     * never an existing file, which the caller would then overwrite.
     */
    fun reserveUniqueFile(dir: File, safeName: String): File? {
        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val ext = if (dot > 0) safeName.substring(dot) else ""
        for (i in 0 until 999) {
            val candidate = if (i == 0) File(dir, safeName) else File(dir, "$stem ($i)$ext")
            val created = runCatching { candidate.createNewFile() }.getOrDefault(false)
            if (created) return candidate
        }
        return null
    }
}
