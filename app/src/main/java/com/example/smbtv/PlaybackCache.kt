package com.example.smbtv

/**
 * In-memory block cache for one playback session.
 *
 * Blocks fetched from SMB stay in RAM for as long as the player screen is open, so seeking back
 * (or forward again) into a part that was already read is served without another SMB request.
 * The cache is bounded by [maxBytes] with least-recently-used eviction and is dropped when the
 * player is left ([clear]) or another media item is opened ([select]). Nothing is written to disk.
 */
class PlaybackCache(val blockSize: Int, maxBytes: Long) {

    private val budget = maxBytes.coerceAtLeast(blockSize.toLong())

    /** Access-order map: iterating entries goes from least to most recently used. */
    private val blocks = object : LinkedHashMap<Long, ByteArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = false
    }
    private var cachedBytes = 0L
    private var owner: String? = null

    /** Keeps the blocks of [key] (same media item) or drops everything for a different one. */
    @Synchronized
    fun select(key: String) {
        if (owner != key) {
            blocks.clear()
            cachedBytes = 0
            owner = key
        }
    }

    /** The block at [index] for [key], or null when it was not fetched yet or belongs to another item. */
    @Synchronized
    fun get(key: String, index: Long): ByteArray? =
        if (owner == key) blocks[index] else null

    @Synchronized
    fun put(key: String, index: Long, data: ByteArray) {
        if (owner != key) return
        val old = blocks.put(index, data)
        if (old != null) cachedBytes -= old.size
        cachedBytes += data.size
        // Evict least recently used blocks, never the one just stored.
        val it = blocks.entries.iterator()
        while (cachedBytes > budget && blocks.size > 1 && it.hasNext()) {
            val eldest = it.next()
            if (eldest.key == index) continue
            it.remove()
            cachedBytes -= eldest.value.size
        }
    }

    /** Drops every block; called when the player screen is left. */
    @Synchronized
    fun clear() {
        blocks.clear()
        cachedBytes = 0
        owner = null
    }

    @Synchronized
    fun cachedBytes(): Long = cachedBytes

    companion object {
        private const val MIN_BYTES = 16L * 1024 * 1024
        private const val MAX_BYTES = 64L * 1024 * 1024

        /** One block per parallel read chunk, so a refill fills whole blocks. */
        fun forProfile(profile: BufferProfile): PlaybackCache {
            val blockSize = (profile.readAheadBytes / profile.parallelReads.coerceAtLeast(1)).coerceAtLeast(1)
            val heap = runCatching { Runtime.getRuntime().maxMemory() }.getOrDefault(MIN_BYTES * 8)
            val budget = (heap / 8).coerceIn(MIN_BYTES, MAX_BYTES)
            return PlaybackCache(blockSize, budget)
        }
    }
}
