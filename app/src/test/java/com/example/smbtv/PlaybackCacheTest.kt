package com.example.smbtv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackCacheTest {

    @Test
    fun evictsLeastRecentlyUsedBlocks() {
        val cache = PlaybackCache(blockSize = 10, maxBytes = 30)
        cache.select("a")
        cache.put("a", 0, ByteArray(10))
        cache.put("a", 1, ByteArray(10))
        cache.put("a", 2, ByteArray(10))
        assertNotNull(cache.get("a", 0)) // touches 0, making 1 the oldest
        cache.put("a", 3, ByteArray(10))
        assertNull(cache.get("a", 1))
        assertNotNull(cache.get("a", 0))
        assertNotNull(cache.get("a", 3))
        assertEquals(30L, cache.cachedBytes())
    }

    @Test
    fun selectingAnotherItemDropsTheOldBlocks() {
        val cache = PlaybackCache(blockSize = 10, maxBytes = 100)
        cache.select("first")
        cache.put("first", 0, ByteArray(10))
        cache.select("second")
        assertNull(cache.get("first", 0))
        assertNull(cache.get("second", 0))
        assertEquals(0L, cache.cachedBytes())
        // A late fill of the item that was left must not land in the new item's cache.
        cache.put("first", 1, ByteArray(10))
        assertNull(cache.get("second", 1))
        assertNull(cache.get("first", 1))
        assertEquals(0L, cache.cachedBytes())
    }

    @Test
    fun clearDropsEverything() {
        val cache = PlaybackCache(blockSize = 10, maxBytes = 100)
        cache.select("a")
        cache.put("a", 0, ByteArray(10))
        cache.clear()
        assertNull(cache.get("a", 0))
        assertEquals(0L, cache.cachedBytes())
        // The same key has to be selected again after clearing.
        cache.put("a", 0, ByteArray(10))
        assertNull(cache.get("a", 0))
    }
}
