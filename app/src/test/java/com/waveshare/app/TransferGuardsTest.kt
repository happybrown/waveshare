package com.waveshare.app

import com.waveshare.app.discovery.BeaconGuard
import com.waveshare.app.transfer.IpRateLimiter
import com.waveshare.app.transfer.PartCleanup
import com.waveshare.app.transfer.StorageReservation
import com.waveshare.app.transfer.TransferProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TransferGuardsTest {

    @Test
    fun ipRateLimiterCapsConcurrentAndAttempts() {
        val limiter = IpRateLimiter(maxAttemptsPerWindow = 3, windowMs = 60_000, maxConcurrentPerIp = 2)
        assertTrue(limiter.tryAcquire("192.168.0.2", 0))
        assertTrue(limiter.tryAcquire("192.168.0.2", 1))
        // Concurrent cap reached even though attempts remain.
        assertFalse(limiter.tryAcquire("192.168.0.2", 2))
        // Another IP is unaffected.
        assertTrue(limiter.tryAcquire("192.168.0.3", 2))
        limiter.release("192.168.0.2")
        assertTrue(limiter.tryAcquire("192.168.0.2", 3))
        limiter.release("192.168.0.2")
        // Attempt window exhausted (3 attempts recorded).
        assertFalse(limiter.tryAcquire("192.168.0.2", 4))
        // After the window slides past, attempts are allowed again.
        assertTrue(limiter.tryAcquire("192.168.0.2", 60_001))
    }

    @Test
    fun storageReservationAccountsAcrossSessions() {
        val reservation = StorageReservation()
        assertTrue(reservation.tryReserve(availableBytes = 100, requiredBytes = 60))
        // Second session sees only 40 unreserved bytes.
        assertFalse(reservation.tryReserve(availableBytes = 100, requiredBytes = 41))
        assertTrue(reservation.tryReserve(availableBytes = 100, requiredBytes = 40))
        reservation.release(60)
        assertEquals(40L, reservation.reserved())
        assertTrue(reservation.tryReserve(availableBytes = 100, requiredBytes = 60))
        // Overflow cannot wrap into a pass.
        assertFalse(reservation.tryReserve(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun stalePartsAreCleanedButClaimedAndFreshSurvive() {
        val dir = Files.createTempDirectory("waveshare-parts-").toFile()
        try {
            val now = System.currentTimeMillis()
            val old = File(dir, ".a.bin.0123456789ab.part").apply {
                writeText("x"); setLastModified(now - PartCleanup.PART_TTL_MS - 1)
            }
            val oldMeta = File(dir, ".a.bin.0123456789ab.part.meta").apply {
                writeText("x"); setLastModified(now - PartCleanup.PART_TTL_MS - 1)
            }
            val claimed = File(dir, ".b.bin.0123456789ab.part").apply {
                writeText("x"); setLastModified(now - PartCleanup.PART_TTL_MS - 1)
            }
            val fresh = File(dir, ".c.bin.0123456789ab.part").apply { writeText("x") }
            val other = File(dir, "keep.txt").apply {
                writeText("x"); setLastModified(now - PartCleanup.PART_TTL_MS - 1)
            }
            val deleted = PartCleanup.cleanupStaleParts(
                dir, now, protectedPaths = setOf(claimed.absolutePath)
            )
            assertEquals(2, deleted)
            assertFalse(old.exists())
            assertFalse(oldMeta.exists())
            assertTrue(claimed.exists())
            assertTrue(fresh.exists())
            assertTrue(other.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sha256FormatValidation() {
        assertTrue(TransferProtocol.isValidSha256("a".repeat(64)))
        assertTrue(TransferProtocol.isValidSha256("0123456789abcdef".repeat(4)))
        assertTrue(TransferProtocol.isValidSha256("A".repeat(64)))
        assertFalse(TransferProtocol.isValidSha256("a".repeat(63)))
        assertFalse(TransferProtocol.isValidSha256("g".repeat(64)))
        assertFalse(TransferProtocol.isValidSha256(""))
        assertFalse(TransferProtocol.isValidSha256("nosha"))
    }

    @Test
    fun beaconGuardBoundsIdsPerIpAndHijack() {
        val guard = BeaconGuard(maxIdsPerIp = 2, minPacketIntervalMs = 250, bindingFreshMs = 6_000)
        assertTrue(guard.tryAdmit("id1", "192.168.0.2", 0))
        // Same IP too soon: rate-limited.
        assertFalse(guard.tryAdmit("id2", "192.168.0.2", 100))
        assertTrue(guard.tryAdmit("id2", "192.168.0.2", 300))
        // Third distinct id from one IP: refused (map flooding bound).
        assertFalse(guard.tryAdmit("id3", "192.168.0.2", 600))
        // Fresh id cannot be hijacked from another IP...
        assertFalse(guard.tryAdmit("id1", "192.168.0.9", 700))
        // ...but can rebind once the binding is stale (device got a new IP).
        assertTrue(guard.tryAdmit("id1", "192.168.0.9", 6_001))
        // Publish debounce.
        assertTrue(guard.shouldPublish(10_000))
        assertFalse(guard.shouldPublish(10_100))
        assertTrue(guard.shouldPublish(10_600))
    }
}
