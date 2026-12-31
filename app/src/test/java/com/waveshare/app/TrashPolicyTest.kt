package com.waveshare.app

import com.waveshare.app.util.TrashMeta
import com.waveshare.app.util.TrashPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrashPolicyTest {

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun itemOlderThanThirtyDaysExpires() {
        val now = 1_800_000_000_000L
        assertTrue(TrashPolicy.isExpired(now - 30 * day, now))
        assertTrue(TrashPolicy.isExpired(now - 31 * day, now))
    }

    @Test
    fun itemYoungerThanThirtyDaysIsKept() {
        val now = 1_800_000_000_000L
        assertFalse(TrashPolicy.isExpired(now - 29 * day, now))
        assertFalse(TrashPolicy.isExpired(now - day, now))
        // One millisecond short of the boundary is still kept.
        assertFalse(TrashPolicy.isExpired(now - 30 * day + 1, now))
        assertFalse(TrashPolicy.isExpired(now, now))
    }

    @Test
    fun unknownDeletionTimeIsNeverExpired() {
        val now = 1_800_000_000_000L
        assertFalse(TrashPolicy.isExpired(0L, now))
        assertFalse(TrashPolicy.isExpired(-1L, now))
    }

    @Test
    fun customRetentionWindowIsHonoured() {
        val now = 1_000L
        assertTrue(TrashPolicy.isExpired(500L, now, retentionMs = 500L))
        assertFalse(TrashPolicy.isExpired(600L, now, retentionMs = 500L))
    }

    @Test
    fun expiredIdsSelectsOnlyOldItems() {
        val now = 1_800_000_000_000L
        val entries = listOf(
            TrashMeta("old-1", 100, now - 40 * day),
            TrashMeta("fresh", 200, now - 3 * day),
            TrashMeta("old-2", 300, now - 30 * day),
            TrashMeta("unknown", 400, 0L)
        )
        assertEquals(listOf("old-1", "old-2"), TrashPolicy.expiredIds(entries, now))
    }

    @Test
    fun totalBytesSumsKnownSizesAndIgnoresUnknownOnes() {
        val entries = listOf(
            TrashMeta("a", 1024L, 1L),
            TrashMeta("b", -1L, 2L),
            TrashMeta("c", 2048L, 3L)
        )
        assertEquals(3072L, TrashPolicy.totalBytes(entries))
        assertEquals(0L, TrashPolicy.totalBytes(emptyList()))
    }

    @Test
    fun summaryShowsCountAndHumanSize() {
        val now = 1_800_000_000_000L
        val entries = listOf(
            TrashMeta("a", 1024L * 1024L, now),
            TrashMeta("b", 1536L * 1024L, now)
        )
        // 2.5 MB total
        assertEquals("2개 · 2.5 MB", TrashPolicy.summary(entries))
        assertEquals("0개 · 0 B", TrashPolicy.summary(emptyList()))
    }
}
