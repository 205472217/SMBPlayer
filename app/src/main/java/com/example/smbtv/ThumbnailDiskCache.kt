package com.example.smbtv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-disk cache for grid thumbnails ("thumbs") and folder covers ("covers"), keyed by a
 * caller-computed string and stored under hashed file names. Thumbnails are capped at
 * [MAX_BYTES] and the oldest are deleted first; covers are never pruned so a folder keeps its
 * artwork across launches. Writes go through a temporary file and rename, so a crash can never
 * leave a half-written image behind.
 */
class ThumbnailDiskCache(private val root: File) {

    fun get(key: String, cover: Boolean): Bitmap? {
        if (!cover) pruneThumbsOnce()
        val file = file(key, cover)
        if (!file.isFile) return null
        val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() ?: return null
        // Touch so the disk's oldest-first cleanup reflects recent use.
        file.setLastModified(System.currentTimeMillis())
        return bitmap
    }

    fun put(key: String, bitmap: Bitmap, cover: Boolean) {
        val file = file(key, cover)
        val tmp = File(file.parentFile, file.name + ".tmp")
        val written = runCatching {
            tmp.outputStream().use { out ->
                val format = if (bitmap.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                bitmap.compress(format, 85, out)
            }
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }.getOrDefault(false)
        if (!written) runCatching { tmp.delete() }
        if (!cover) pruneThumbsOnce()
    }

    private fun file(key: String, cover: Boolean): File {
        val dir = File(root, if (cover) "covers" else "thumbs")
        if (!dir.isDirectory) dir.mkdirs()
        return File(dir, hash(key) + ".img")
    }

    private fun hash(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** Runs at most once per process; covers are deliberately left alone. */
    private fun pruneThumbsOnce() {
        if (!pruned.compareAndSet(false, true)) return
        val files = File(root, "thumbs").listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_BYTES) break
            total -= file.length()
            runCatching { file.delete() }
        }
    }

    private companion object {
        const val MAX_BYTES = 256L * 1024 * 1024
        val pruned = AtomicBoolean(false)
    }
}
