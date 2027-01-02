package com.waveshare.app.transfer

import java.io.File

/**
 * Per-IP admission control for incoming connections.
 *
 * The pair-prompt gate only runs after a full handshake, so without this a peer
 * could repeat handshakes forever (online SAS guessing: each completed
 * handshake shows a fresh 6-digit code, and the sender-side dialog is the only
 * thing that would notice) or hold every receive slot with slow-drip sockets.
 * Attempts are counted in a sliding window and concurrent connections per IP
 * are capped; excess connections are closed at accept() time.
 */
class IpRateLimiter(
    private val maxAttemptsPerWindow: Int = 30,
    private val windowMs: Long = 60_000L,
    private val maxConcurrentPerIp: Int = 2
) {
    private val attempts = HashMap<String, ArrayDeque<Long>>()
    private val concurrent = HashMap<String, Int>()

    /** True when a new connection from [ip] may proceed; records the attempt. */
    @Synchronized
    fun tryAcquire(ip: String, nowMs: Long): Boolean {
        if ((concurrent[ip] ?: 0) >= maxConcurrentPerIp) return false
        val times = attempts.getOrPut(ip) { ArrayDeque() }
        while (times.isNotEmpty() && nowMs - times.first() >= windowMs) times.removeFirst()
        if (times.size >= maxAttemptsPerWindow) return false
        times.addLast(nowMs)
        concurrent[ip] = (concurrent[ip] ?: 0) + 1
        // Bound the bookkeeping itself: drop IPs with no recent attempts.
        if (attempts.size > 256) {
            attempts.entries.removeIf { it.value.isEmpty() || nowMs - it.value.last() >= windowMs }
        }
        return true
    }

    @Synchronized
    fun release(ip: String) {
        val n = (concurrent[ip] ?: 0) - 1
        if (n <= 0) concurrent.remove(ip) else concurrent[ip] = n
    }
}

/**
 * Cross-session storage reservation ledger.
 *
 * Each receive session used to check free space on its own, so four concurrent
 * sessions could each pass against the same free bytes and together fill the
 * disk. A session now reserves its required bytes (staging + commit copy)
 * before the pair prompt and releases them when it ends; a new session only
 * passes when the currently free space covers its own need plus everything
 * already reserved by sessions still running.
 */
class StorageReservation {
    private var reservedBytes = 0L

    @Synchronized
    fun tryReserve(availableBytes: Long, requiredBytes: Long): Boolean {
        if (requiredBytes < 0L) return false
        // Overflow-safe: required + reserved must not wrap past Long.MAX_VALUE.
        if (requiredBytes > Long.MAX_VALUE - reservedBytes) return false
        if (availableBytes < requiredBytes + reservedBytes) return false
        reservedBytes += requiredBytes
        return true
    }

    @Synchronized
    fun release(requiredBytes: Long) {
        reservedBytes = (reservedBytes - requiredBytes).coerceAtLeast(0L)
    }

    @Synchronized
    fun reserved(): Long = reservedBytes
}

/** Stale `.part` cleanup: interrupted receives otherwise accumulate forever. */
object PartCleanup {
    /** A `.part` untouched for this long is abandoned; resume after a week is not expected. */
    const val PART_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * Deletes `.part`/`.part.meta` files in [dir] older than [ttlMs]. Files in
     * [protectedPaths] (claimed by a live session) are never touched, however
     * old their mtime looks. Returns how many files were deleted.
     */
    fun cleanupStaleParts(
        dir: File,
        nowMs: Long,
        ttlMs: Long = PART_TTL_MS,
        protectedPaths: Set<String> = emptySet()
    ): Int {
        val files = dir.listFiles() ?: return 0
        var deleted = 0
        for (f in files) {
            if (!f.isFile) continue
            val name = f.name
            if (!name.endsWith(".part") && !name.endsWith(".part.meta")) continue
            if (f.absolutePath in protectedPaths) continue
            if (nowMs - f.lastModified() < ttlMs) continue
            if (f.delete()) deleted++
        }
        return deleted
    }
}
