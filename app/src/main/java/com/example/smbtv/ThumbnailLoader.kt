package com.example.smbtv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Width the grid asks for; covers are prefetched at the same size so the cache hits. */
internal const val THUMBNAIL_PX = 400

/**
 * Loads small, upright thumbnails for the browser's grid mode straight over SMB.
 *
 * Results are kept in an in-memory [LruCache] and, when [cacheDir] is given, in a
 * [ThumbnailDiskCache] so scrolling and reopening a folder are instant. At most [CONCURRENCY]
 * SMB reads run at once so a low-power box is never flooded. Failed media lookups are remembered
 * to avoid retrying a broken file on every scroll; folder covers are re-probed next time instead.
 */
class ThumbnailLoader(
    private val source: SmbSource,
    private val useFolderCovers: Boolean = false,
    cacheDir: File? = null,
) {

    private val disk = cacheDir?.let { ThumbnailDiskCache(it) }
    private val sourceKey = "${source.host}:${source.port}/${source.share}"

    private val cache = object : LruCache<String, Bitmap>(cacheBytes()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    /** Failures with an expiry, so a transient network error is retried later in the session. */
    private val failed = ConcurrentHashMap<String, Long>()

    /** Last cover probe per folder, so repeated visits reuse the result instead of re-statting. */
    private val probes = ConcurrentHashMap<String, Probe>()
    private val semaphore = Semaphore(CONCURRENCY)

    suspend fun load(item: GridItem, targetPx: Int): Bitmap? =
        if (item.isDir) loadFolderCover(item, targetPx) else loadMedia(item, targetPx)

    /**
     * Warms the covers of [items] (the current folder's immediate subfolders); one level only.
     * Runs sequentially and yields between folders, so it uses a single permit and stops as soon
     * as the caller cancels — it must never make opening the next folder feel slow.
     */
    suspend fun prefetch(items: List<GridItem>, targetPx: Int) {
        for (item in items) {
            yield()
            load(item, targetPx)
        }
    }

    private suspend fun loadMedia(item: GridItem, targetPx: Int): Bitmap? {
        val key = "f:$sourceKey:${item.path}:${item.size}:${item.modified}"
        cache.get(key)?.let { return it }
        val retryAfter = failed[key]
        if (retryAfter != null && retryAfter > System.currentTimeMillis()) return null

        val bitmap = withContext(Dispatchers.IO) {
            semaphore.withPermit {
                disk?.get(key, cover = false) ?: attempt {
                    when {
                        item.isVideo -> videoThumb(item.path, item.size, targetPx)
                        item.isImage -> imageThumb(item.path, item.size, targetPx)
                        else -> null
                    }
                }?.also { disk?.put(key, it, cover = false) }
            }
        }

        if (bitmap != null) cache.put(key, bitmap) else rememberFailure(key)
        return bitmap
    }

    /** First existing cover image of the folder decoded for its tile, or null for the default icon. */
    private suspend fun loadFolderCover(item: GridItem, targetPx: Int): Bitmap? {
        if (!useFolderCovers) return null

        val cover = withContext(Dispatchers.IO) {
            semaphore.withPermit { findCover(item.path, item.modified) }
        } ?: return null

        // The key includes the cover file's own size and time, so editing it invalidates the cache.
        val key = "c:$sourceKey:${cover.path}:${cover.size}:${cover.modified}"
        cache.get(key)?.let { return it }

        val bitmap = withContext(Dispatchers.IO) {
            semaphore.withPermit {
                disk?.get(key, cover = true) ?: attempt { imageThumb(cover.path, cover.size, targetPx) }
                    ?.also { disk?.put(key, it, cover = true) }
            }
        }
        if (bitmap != null) cache.put(key, bitmap)
        return bitmap
    }

    private class Cover(val path: String, val size: Long, val modified: Long)

    private class Probe(val cover: Cover?, val dirModified: Long, val at: Long)

    /**
     * Reuses a recent probe for [dir] while its parent-listing modified time is unchanged (a cover
     * added/removed bumps that time, causing an immediate re-check). [COVER_PROBE_TTL_MS] covers
     * an in-place edit of folder.jpg, and keeps navigating folders from re-statting every child.
     * A transient network failure is never cached as "no cover", so it is retried next time.
     */
    private fun findCover(dir: String, dirModified: Long): Cover? {
        val now = System.currentTimeMillis()
        probes[dir]?.let { probe ->
            if (probe.dirModified == dirModified && now - probe.at < COVER_PROBE_TTL_MS) return probe.cover
        }

        var cover: Cover? = null
        var unavailable = false
        for (name in COVER_NAMES) {
            val path = if (dir.isEmpty()) name else "$dir/$name"
            when (val result = Smb.probe(source, path)) {
                is Smb.StatResult.Found -> {
                    cover = Cover(path, result.stat.size, result.stat.modified)
                    break
                }
                Smb.StatResult.NotFound -> Unit
                // Don't burn through every candidate name when the connection itself is failing.
                Smb.StatResult.Unavailable -> {
                    unavailable = true
                    break
                }
            }
        }
        if (!unavailable) {
            if (probes.size > MAX_PROBES) probes.clear()
            probes[dir] = Probe(cover, dirModified, now)
        }
        return cover
    }

    /** Forgets remembered failures so returning to the browser retries tiles that hit a hiccup. */
    fun clearFailures() = failed.clear()

    /** Decodes a photo with heavy downsampling, applying its EXIF orientation. */
    private fun imageThumb(path: String, size: Long, targetPx: Int): Bitmap? {
        if (size <= 0L || size > MAX_IMAGE_BYTES) return null
        // Camera RAW can't be decoded here and its embedded preview would need a full read; show an icon.
        if (path.substringAfterLast('.').lowercase() in RAW_EXTENSIONS) return null
        val bytes = readAll(path) ?: return null
        return decode(bytes, targetPx)
    }

    /** Extracts the frame at [thumbnailSeekMs], falling back to the first frame for short clips. */
    private fun videoThumb(path: String, size: Long, targetPx: Int): Bitmap? {
        if (size <= 0L) return null
        val file = try {
            Smb.openFile(source, path)
        } catch (e: Exception) {
            return null
        }
        try {
            val data = SmbRandomAccess(file, size)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(data)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

                val atUs = thumbnailSeekMs(durationMs) * 1_000L
                val frame = frameAt(retriever, atUs, width, height, targetPx)
                    ?: if (atUs != 0L) frameAt(retriever, 0L, width, height, targetPx) else null
                return frame?.let { rotate(it, rotation) }
            } finally {
                runCatching { retriever.release() }
            }
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { file.close() }
        }
    }

    private fun frameAt(
        retriever: MediaMetadataRetriever,
        atUs: Long,
        width: Int,
        height: Int,
        targetPx: Int,
    ): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && width > 0 && height > 0) {
            val (dstWidth, dstHeight) = fitWithin(width, height, targetPx)
            retriever.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstWidth, dstHeight)
        } else {
            retriever.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaleWithin(it, targetPx) }
        }

    /** Reads a whole file through a low-priority read-ahead that can't starve playback threads. */
    private fun readAll(path: String): ByteArray? {
        val data = SmbDataSource(
            { if (it == source.id) source else null },
            BufferProfile.LOW,
            SmbDataSource.BACKGROUND_POOL,
        )
        try {
            val length = data.open(DataSpec(smbUri(source.id, path)))
            val count = length.coerceIn(1L, MAX_IMAGE_BYTES).toInt()
            val bytes = ByteArray(count)
            var got = 0
            while (got < count) {
                val n = data.read(bytes, got, count - got)
                if (n == C.RESULT_END_OF_INPUT) break
                got += n
            }
            return if (got == 0) null else if (got == count) bytes else bytes.copyOf(got)
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { data.close() }
        }
    }

    private fun decode(bytes: ByteArray, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx || bounds.outHeight / (sample * 2) >= targetPx) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null

        val rotation = runCatching {
            val exif = ExifInterface(ByteArrayInputStream(bytes))
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        }.getOrDefault(0)
        return rotate(decoded, rotation)
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap =
        if (degrees % 360 == 0) {
            bitmap
        } else {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
        }

    private fun scaleWithin(bitmap: Bitmap, maxPx: Int): Bitmap {
        val (w, h) = fitWithin(bitmap.width, bitmap.height, maxPx)
        return if (w == bitmap.width && h == bitmap.height) bitmap else Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun fitWithin(width: Int, height: Int, maxPx: Int): Pair<Int, Int> {
        val longest = max(width, height)
        if (longest <= maxPx) return width to height
        val scale = maxPx.toFloat() / longest
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }

    private inline fun <T> attempt(block: () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    private fun rememberFailure(key: String) {
        if (failed.size > MAX_FAILED) failed.clear()
        failed[key] = System.currentTimeMillis() + FAILURE_RETRY_MS
    }

    private companion object {
        const val CONCURRENCY = 3
        const val MAX_IMAGE_BYTES = 24L * 1024 * 1024
        const val MAX_FAILED = 2000
        const val FAILURE_RETRY_MS = 5 * 60_000L
        const val MAX_PROBES = 5000
        const val COVER_PROBE_TTL_MS = 60_000L
        val COVER_NAMES = listOf("folder.jpg", "folder.jpeg", "folder.png", "folder.webp")

        fun cacheBytes(): Int {
            val max = Runtime.getRuntime().maxMemory()
            return (max / 8).coerceAtMost(64L * 1024 * 1024).toInt()
        }
    }
}

/**
 * Time to grab a video's poster frame: 30 s in, but the midpoint of clips 30 s or shorter (where
 * 30 s would be past the end). Zero duration (unknown) also tries 30 s, then the caller falls back
 * to the first frame if that seek yields nothing.
 */
internal fun thumbnailSeekMs(durationMs: Long): Long = when {
    durationMs <= 0L -> 30_000L
    durationMs <= 30_000L -> durationMs / 2
    else -> 30_000L
}
