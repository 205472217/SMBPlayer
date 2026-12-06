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
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Loads small, upright thumbnails for the browser's grid mode straight over SMB.
 *
 * Results are kept in an in-memory [LruCache]; at most [CONCURRENCY] SMB reads run at once so a
 * low-power box is never flooded. Failed lookups are remembered to avoid retrying a broken file on
 * every scroll. Folder covers ("folder.jpg" etc.) are probed lazily and cached with the folder's
 * modification time, so adding a cover later invalidates the old result.
 */
class ThumbnailLoader(
    private val source: SmbSource,
    private val useFolderCovers: Boolean = false,
) {

    private val cache = object : LruCache<String, Bitmap>(cacheBytes()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val semaphore = Semaphore(CONCURRENCY)

    suspend fun load(item: GridItem, targetPx: Int): Bitmap? {
        val key = key(item)
        cache.get(key)?.let { return it }
        if (key in failed) return null

        val bitmap = withContext(Dispatchers.IO) {
            semaphore.withPermit {
                try {
                    when {
                        item.isDir -> if (useFolderCovers) folderCover(item.path, targetPx) else null
                        item.isVideo -> videoThumb(item.path, item.size, targetPx)
                        item.isImage -> imageThumb(item.path, item.size, targetPx)
                        else -> null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
        }

        if (bitmap != null) {
            cache.put(key, bitmap)
        } else {
            rememberFailure(key)
        }
        return bitmap
    }

    /** First existing cover image of [dir] decoded for a tile, or null to use the default folder icon. */
    private fun folderCover(dir: String, targetPx: Int): Bitmap? {
        for (name in COVER_NAMES) {
            val path = if (dir.isEmpty()) name else "$dir/$name"
            val size = Smb.sizeOrNull(source, path) ?: continue
            return imageThumb(path, size, targetPx)
        }
        return null
    }

    /** Decodes a photo with heavy downsampling, applying its EXIF orientation. */
    private fun imageThumb(path: String, size: Long, targetPx: Int): Bitmap? {
        if (size <= 0L || size > MAX_IMAGE_BYTES) return null
        // Camera RAW can't be decoded here and its embedded preview would need a full read; show an icon.
        if (path.substringAfterLast('.').lowercase() in RAW_EXTENSIONS) return null
        val bytes = readAll(path) ?: return null
        return decode(bytes, targetPx)
    }

    /** Extracts a representative frame (about 10% in) from a video via [MediaMetadataRetriever]. */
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
                val atUs = durationMs * 1_000L / 10
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0

                val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && width > 0 && height > 0) {
                    val (dstWidth, dstHeight) = fitWithin(width, height, targetPx)
                    retriever.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstWidth, dstHeight)
                } else {
                    retriever.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { scaleWithin(it, targetPx) }
                }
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

    /** Reads a whole file through [SmbDataSource]'s parallel read-ahead. */
    private fun readAll(path: String): ByteArray? {
        val data = SmbDataSource({ if (it == source.id) source else null })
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

    private fun key(item: GridItem): String = when {
        item.isDir -> "d:${source.id}:${item.path}:${item.modified}"
        else -> "f:${source.id}:${item.path}:${item.size}:${item.modified}"
    }

    private fun rememberFailure(key: String) {
        if (failed.size > MAX_FAILED) failed.clear()
        failed.add(key)
    }

    private companion object {
        const val CONCURRENCY = 3
        const val MAX_IMAGE_BYTES = 24L * 1024 * 1024
        const val MAX_FAILED = 2000
        val COVER_NAMES = listOf("folder.jpg", "folder.jpeg", "folder.png")

        fun cacheBytes(): Int {
            val max = Runtime.getRuntime().maxMemory()
            return (max / 8).coerceAtMost(64L * 1024 * 1024).toInt()
        }
    }
}
