package com.waveshare.app.util

/** The trash metadata needed to decide expiry and total usage. */
data class TrashMeta(
    val id: String,
    val size: Long,
    val deletedAtMs: Long
)

/**
 * Rules for the app-private trash folder: items older than [RETENTION_DAYS] days are removed
 * automatically, and the trash header shows how much is kept.
 *
 * Pure Kotlin (no Android types) so every boundary is unit-tested on the JVM.
 */
object TrashPolicy {

    const val RETENTION_DAYS = 30
    const val RETENTION_MS = RETENTION_DAYS * 24L * 60L * 60L * 1000L

    /**
     * True once [deletedAtMs] is at least [retentionMs] in the past. A missing/unknown
     * timestamp (<= 0) is never expired: unknown age must not silently delete a file.
     */
    fun isExpired(deletedAtMs: Long, nowMs: Long, retentionMs: Long = RETENTION_MS): Boolean {
        if (deletedAtMs <= 0L) return false
        return nowMs - deletedAtMs >= retentionMs
    }

    /** Ids of the entries that should be purged at [nowMs]. */
    fun expiredIds(
        entries: List<TrashMeta>,
        nowMs: Long,
        retentionMs: Long = RETENTION_MS
    ): List<String> = entries.filter { isExpired(it.deletedAtMs, nowMs, retentionMs) }.map { it.id }

    /** Sum of the kept item sizes; unknown (negative) sizes count as zero. */
    fun totalBytes(entries: List<TrashMeta>): Long =
        entries.sumOf { if (it.size > 0L) it.size else 0L }

    /** Trash header summary: item count and total size, e.g. `3개 · 12.4 MB`. */
    fun summary(entries: List<TrashMeta>): String =
        "${entries.size}개 · ${FileMetadataFormat.formatSize(totalBytes(entries))}"
}
