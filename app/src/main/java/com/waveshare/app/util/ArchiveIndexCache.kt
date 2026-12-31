package com.waveshare.app.util

/**
 * Small in-memory LRU cache for archive (ZIP / TAR / TAR.GZ / GZ) entry listings.
 *
 * Listing an archive means streaming it from the start, probing its filename charset and
 * reading every header. Searching inside a ZIP or stepping into its folders used to do that
 * all over again for every keystroke / folder tap. The entry list is keyed by
 * `uri|size|modified`, so a rebuilt or replaced archive simply misses the cache instead of
 * showing stale entries.
 *
 * Kept free of Android dependencies so it can be unit-tested on the JVM.
 */
class ArchiveIndexCache<V>(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val map = object : LinkedHashMap<String, List<V>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<V>>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: String): List<V>? = map[key]

    @Synchronized
    fun put(key: String, items: List<V>) {
        map[key] = items
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size

    companion object {
        /** How many different archives stay indexed at once. */
        const val DEFAULT_MAX_ENTRIES = 4

        /** Cache key: an archive changes when its uri, byte size or modified time changes. */
        fun key(uri: String, size: Long, modified: Long): String = "$uri|$size|$modified"
    }
}
