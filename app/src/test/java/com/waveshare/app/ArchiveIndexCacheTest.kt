package com.waveshare.app

import com.waveshare.app.util.ArchiveIndexCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveIndexCacheTest {

    @Test
    fun keyChangesWithUriSizeOrModifiedTime() {
        val base = ArchiveIndexCache.key("content://docs/1", 100L, 500L)
        assertEquals("content://docs/1|100|500", base)
        assertEquals(base, ArchiveIndexCache.key("content://docs/1", 100L, 500L))
        assert(base != ArchiveIndexCache.key("content://docs/2", 100L, 500L))
        assert(base != ArchiveIndexCache.key("content://docs/1", 101L, 500L))
        assert(base != ArchiveIndexCache.key("content://docs/1", 100L, 501L))
    }

    @Test
    fun storesAndReturnsTheSameListing() {
        val cache = ArchiveIndexCache<String>(maxEntries = 2)
        val key = ArchiveIndexCache.key("file:///a.zip", 10L, 20L)
        assertNull(cache.get(key))
        cache.put(key, listOf("a.txt", "b.txt"))
        assertEquals(listOf("a.txt", "b.txt"), cache.get(key))
        assertEquals(1, cache.size())
    }

    @Test
    fun evictsLeastRecentlyUsedBeyondCapacity() {
        val cache = ArchiveIndexCache<Int>(maxEntries = 2)
        cache.put("a", listOf(1))
        cache.put("b", listOf(2))
        // Touching "a" makes "b" the eldest entry.
        assertNotNull(cache.get("a"))
        cache.put("c", listOf(3))
        assertEquals(2, cache.size())
        assertNotNull(cache.get("a"))
        assertNull(cache.get("b"))
        assertEquals(listOf(3), cache.get("c"))
    }

    @Test
    fun clearDropsEverything() {
        val cache = ArchiveIndexCache<Int>()
        cache.put("a", listOf(1))
        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache.get("a"))
    }
}
