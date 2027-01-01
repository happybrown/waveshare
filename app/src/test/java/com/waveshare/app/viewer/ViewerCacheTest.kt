package com.waveshare.app.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerCacheTest {

    @Test
    fun entryFileNameIsDeterministicAndUniquePerEntry() {
        val a1 = ViewerCache.entryFileName("content://archive/1|0|100", "dir/a.jpg")
        val a2 = ViewerCache.entryFileName("content://archive/1|0|100", "dir/a.jpg")
        val b = ViewerCache.entryFileName("content://archive/1|0|100", "dir/b.jpg")
        val otherArchive = ViewerCache.entryFileName("content://archive/2|0|100", "dir/a.jpg")
        assertEquals(a1, a2)
        assertNotEquals(a1, b)
        assertNotEquals(a1, otherArchive)
        assertTrue(a1.endsWith(".jpg"))
        assertFalse(a1.contains('/'))
        assertFalse(a1.contains(".."))
    }

    @Test
    fun entryFileNameSanitizesUnsafeExtensions() {
        val traversal = ViewerCache.entryFileName("key", "../../etc/passwd")
        assertTrue(traversal.matches(Regex("[0-9a-f]{32}")))
        val hidden = ViewerCache.entryFileName("key", ".hidden")
        assertTrue(hidden.matches(Regex("[0-9a-f]{32}")))
        val longExt = ViewerCache.entryFileName("key", "file.abcdefghij")
        assertTrue(longExt.matches(Regex("[0-9a-f]{32}")))
        val upper = ViewerCache.entryFileName("key", "video/CLIP.MP4")
        assertTrue(upper.endsWith(".mp4"))
    }

    @Test
    fun safeExtensionHandlesDotsAndPaths() {
        assertEquals("mp4", ViewerCache.safeExtension("a/b/CLIP.MP4"))
        assertEquals("gz", ViewerCache.safeExtension("a.tar.gz"))
        assertEquals("", ViewerCache.safeExtension("noext"))
        assertEquals("", ViewerCache.safeExtension(".hidden"))
        assertEquals("", ViewerCache.safeExtension("bad ext"))
    }

    @Test
    fun cleanupPlanDeletesStaleThenLeastRecentlyUsedUntilUnderCap() {
        val now = 1_000_000_000L
        val files = listOf(
            ViewerCache.CacheFile("old", 100, now - ViewerCache.MAX_AGE_MS - 1000),
            ViewerCache.CacheFile("mid", 100, now - 60_000),
            ViewerCache.CacheFile("new", 100, now - 1_000),
            ViewerCache.CacheFile("recent", 100, now - 10_000)
        )
        val plan = ViewerCache.cleanupPlan(
            files = files,
            maxBytes = 250,
            now = now,
            keep = emptySet(),
            protectRecentMs = 60_000, // "mid" was touched exactly at the boundary: not recent
            maxAgeMs = ViewerCache.MAX_AGE_MS
        )
        // old is stale (age) and mid is evicted to bring 400 -> 200 bytes; both recent files stay.
        assertEquals(listOf("old", "mid"), plan)
    }

    @Test
    fun cleanupPlanKeepsProtectedAndKeptFiles() {
        val now = 1_000_000_000L
        val files = listOf(
            ViewerCache.CacheFile("kept", 100, now - ViewerCache.MAX_AGE_MS - 10),
            ViewerCache.CacheFile("active", 100, now - 5_000),
            ViewerCache.CacheFile("stale", 100, now - ViewerCache.MAX_AGE_MS - 10),
            ViewerCache.CacheFile("lru", 100, now - 30 * 60_000)
        )
        val plan = ViewerCache.cleanupPlan(
            files = files,
            maxBytes = 150,
            now = now,
            keep = setOf("kept")
        )
        assertEquals(listOf("stale", "lru"), plan)
    }

    @Test
    fun cleanupPlanDoesNothingWhenUnderCapAndFresh() {
        val now = 1_000_000_000L
        val files = listOf(
            ViewerCache.CacheFile("a", 100, now - 60_000),
            ViewerCache.CacheFile("b", 100, now - 120_000)
        )
        assertTrue(ViewerCache.cleanupPlan(files, 1000, now).isEmpty())
        assertTrue(ViewerCache.cleanupPlan(emptyList(), 0, now).isEmpty())
    }

    @Test
    fun cleanupPlanDoesNotProtectFarFutureTimestampsForever() {
        val now = 1_000_000_000L
        val files = listOf(
            ViewerCache.CacheFile("future", 100, now + 365L * 24 * 60 * 60 * 1000),
            ViewerCache.CacheFile("kept-future", 100, now + 365L * 24 * 60 * 60 * 1000),
            ViewerCache.CacheFile("fresh", 100, now - 1_000)
        )
        val plan = ViewerCache.cleanupPlan(files, 1000, now, keep = setOf("kept-future"))
        assertEquals(listOf("future"), plan)
    }

    @Test
    fun cleanupPlanEvictsLeastRecentlyUsedOverCap() {
        val now = 1_000_000_000L
        val files = listOf(
            ViewerCache.CacheFile("a", 100, now - 7200_000),
            ViewerCache.CacheFile("b", 100, now - 3600_000),
            ViewerCache.CacheFile("c", 100, now - 1800_000)
        )
        val plan = ViewerCache.cleanupPlan(files, 150, now)
        assertEquals(listOf("a", "b"), plan)
    }
}
