package com.waveshare.app.viewer

import java.security.MessageDigest
import java.util.Locale

/**
 * Pure cache naming and eviction policy for the viewers' temporary files.
 * No Android types, so it runs on the JVM in unit tests.
 */
object ViewerCache {

    const val DIR_ZIP = "viewer-zip"
    const val DIR_DOC = "viewer-doc"

    /** Size caps for the extracted-entry cache and the materialized-document cache. */
    const val MAX_ZIP_CACHE_BYTES = 256L * 1024 * 1024
    const val MAX_DOC_CACHE_BYTES = 200L * 1024 * 1024

    /** Cached files untouched for this long are dropped even when the cache is under its cap. */
    const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    /** Files touched within this window may still be open in a viewer and are never evicted. */
    const val PROTECT_RECENT_MS = 15L * 60 * 1000

    private const val HEX = "0123456789abcdef"

    data class CacheFile(val path: String, val size: Long, val lastModified: Long)

    /**
     * Deterministic, path-safe file name for one archive entry or content item. Each entry gets
     * its own name derived from a SHA-256 of [key] and [entryName], so extracting one item
     * never touches another item's cached file.
     */
    fun entryFileName(key: String, entryName: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$key\n$entryName".toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (b in digest) {
            if (sb.length >= 32) break
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        val ext = safeExtension(entryName)
        return if (ext.isEmpty()) sb.toString() else "$sb.$ext"
    }

    /** Lowercase ASCII-alphanumeric extension of [name] (1..8 chars), or "" when absent/unsafe. */
    fun safeExtension(name: String): String {
        val leaf = name.substringAfterLast('/')
        val dot = leaf.lastIndexOf('.')
        if (dot <= 0 || dot >= leaf.length - 1) return ""
        val ext = leaf.substring(dot + 1).lowercase(Locale.ROOT)
        val ascii = ext.length in 1..8 && ext.all { it in 'a'..'z' || it in '0'..'9' }
        return if (ascii) ext else ""
    }

    /**
     * Paths to delete from one cache directory, in order:
     * 1. files older than [maxAgeMs] that are neither kept nor recently touched,
     * 2. least-recently-used files until the remaining total fits [maxBytes].
     *
     * Files listed in [keep], or touched within [protectRecentMs] of [now], are never returned.
     */
    fun cleanupPlan(
        files: List<CacheFile>,
        maxBytes: Long,
        now: Long,
        keep: Set<String> = emptySet(),
        maxAgeMs: Long = MAX_AGE_MS,
        protectRecentMs: Long = PROTECT_RECENT_MS
    ): List<String> {
        val protectedPaths = HashSet<String>(keep)
        for (f in files) {
            if (f.path in protectedPaths) continue
            // A timestamp far in the future (clock skew) must not protect a file forever:
            // only a small forward skew counts as "recently touched".
            val age = now - f.lastModified
            if (age < protectRecentMs && age > -protectRecentMs) protectedPaths += f.path
        }
        var total = 0L
        for (f in files) total += f.size.coerceAtLeast(0L)

        val candidates = files
            .filter { it.path !in protectedPaths }
            .sortedBy { it.lastModified }
        val deletions = ArrayList<String>()
        val stale = HashSet<String>()

        for (f in candidates) {
            val age = now - f.lastModified
            if (age > maxAgeMs || age < -protectRecentMs) {
                deletions += f.path
                stale += f.path
                total -= f.size.coerceAtLeast(0L)
            }
        }
        if (total <= maxBytes) return deletions

        for (f in candidates) {
            if (total <= maxBytes) break
            if (f.path in stale) continue
            deletions += f.path
            total -= f.size.coerceAtLeast(0L)
        }
        return deletions
    }
}
