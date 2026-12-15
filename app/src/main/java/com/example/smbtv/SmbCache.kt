package com.example.smbtv

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/**
 * Disk cache shared by every playback session, so seeking back to a spot that was already watched
 * is served locally instead of from SMB. Photos bypass it; only [androidx.media3.datasource.cache.CacheDataSource]
 * streaming goes through here.
 */
object SmbCache {

    /** Bump when the cache contents may be inconsistent, so the old directory is discarded. */
    private const val DIR_NAME = "smb-media-v2"
    private const val LEGACY_DIR_NAME = "smb-media"

    private const val MAX_BYTES = 1L * 1024 * 1024 * 1024
    private const val MIN_BYTES = 64L * 1024 * 1024

    @Volatile
    private var instance: SimpleCache? = null

    fun get(context: Context): SimpleCache = instance ?: synchronized(this) {
        instance ?: create(context.applicationContext).also { instance = it }
    }

    private fun create(context: Context): SimpleCache {
        runCatching { File(context.cacheDir, LEGACY_DIR_NAME).deleteRecursively() }
        val dir = File(context.cacheDir, DIR_NAME)
        val free = runCatching { context.cacheDir.usableSpace }.getOrDefault(MAX_BYTES)
        val budget = (free / 4).coerceIn(MIN_BYTES, MAX_BYTES)
        return SimpleCache(dir, LeastRecentlyUsedCacheEvictor(budget), StandaloneDatabaseProvider(context))
    }
}
