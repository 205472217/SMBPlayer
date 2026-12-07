package com.example.smbtv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Streams SMB files straight into ExoPlayer with random access, so seeking
 * works without downloading the file first.
 *
 * SMB reads are latency-bound: each request is a network round trip and the
 * server caps the size of a single read. To keep the pipe full, a refill
 * fetches [READ_AHEAD_BYTES] as [PARALLEL_READS] chunks issued concurrently.
 */
class SmbDataSource(
    private val lookup: (String) -> SmbSource?,
    private val profile: BufferProfile = BufferProfile.STANDARD,
    private val pool: ExecutorService = PLAYBACK_POOL,
) : BaseDataSource(/* isNetwork = */ true) {

    private val cache = ByteArray(profile.readAheadBytes)
    private var cacheStart = -1L
    private var cacheLen = 0

    /**
     * Chunk buffers kept for the next refill. Only reused when the previous refill did not abandon
     * a chunk that could still be writing into them; otherwise a fresh set is allocated (rare).
     */
    private var reusableBuffers: Array<ByteArray>? = null

    private var file: Smb.Handle? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val u = dataSpec.uri
        val src = lookup(u.authority.orEmpty()) ?: throw IOException("Unknown SMB source")
        val path = u.pathSegments.joinToString("/")

        val f = try {
            Smb.openFile(src, path)
        } catch (e: Exception) {
            throw if (e is IOException) e else IOException(e)
        }

        val size = try {
            f.fileInformation.standardInformation.endOfFile
        } catch (e: Exception) {
            // The handle owns a live connection, so a failure here must close it.
            runCatching { f.close() }
            throw if (e is IOException) e else IOException(e)
        }
        file = f
        uri = u
        cacheStart = -1L
        cacheLen = 0

        SmbStats.fileSizes[u.toString()] = size
        position = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else size - position
        remaining = remaining.coerceAtLeast(0L)

        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val f = file ?: return C.RESULT_END_OF_INPUT

        if (position < cacheStart || position >= cacheStart + cacheLen) {
            val n = try {
                refill(f, position)
            } catch (e: Exception) {
                throw if (e is IOException) e else IOException(e)
            }
            if (n <= 0) return C.RESULT_END_OF_INPUT
            cacheStart = position
            cacheLen = n
        }

        val available = cacheStart + cacheLen - position
        val n = min(min(length.toLong(), available), remaining).toInt()
        System.arraycopy(cache, (position - cacheStart).toInt(), buffer, offset, n)
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    /**
     * Fills [cache] with the file bytes starting at [start] and returns the length of the
     * contiguous valid prefix. Chunks are fetched into their own buffers and copied in order, so
     * a slow or stuck chunk only limits how much is returned now instead of stalling the player:
     * the rest is picked up by the next refill. Only a timeout/failure on the very first chunk
     * (no usable bytes) is reported as an error.
     */
    private fun refill(f: Smb.Handle, start: Long): Int {
        val parallel = profile.parallelReads
        val chunk = profile.readAheadBytes / parallel
        if (chunk <= 0) return 0

        val buffers = reusableBuffers?.also { reusableBuffers = null }
            ?: Array(parallel) { ByteArray(chunk) }
        val futures = (0 until parallel).map { i ->
            val at = i.toLong() * chunk
            pool.submit(Callable { readFully(f, start + at, buffers[i], chunk) })
        }

        var valid = 0
        var reusable = true
        for (i in 0 until parallel) {
            val got = try {
                futures[i].get(READ_CHUNK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                reusable = false // this chunk may still be writing into its buffer
                cancelFrom(futures, i)
                if (i == 0) throw IOException("SMB read timed out", e)
                break
            } catch (e: ExecutionException) {
                if (i + 1 < parallel) reusable = false
                cancelFrom(futures, i + 1)
                val cause = e.cause ?: e
                if (i == 0) throw (cause as? IOException ?: IOException(cause))
                break
            } catch (e: InterruptedException) {
                reusable = false
                cancelFrom(futures, i)
                Thread.currentThread().interrupt()
                break
            }
            if (got <= 0) {
                if (i + 1 < parallel) reusable = false
                cancelFrom(futures, i + 1)
                break
            }
            System.arraycopy(buffers[i], 0, cache, i * chunk, got)
            valid += got
            if (got < chunk) {
                if (i + 1 < parallel) reusable = false
                cancelFrom(futures, i + 1)
                break
            }
        }
        if (reusable) reusableBuffers = buffers
        SmbStats.bytesRead.addAndGet(valid.toLong())
        return valid
    }

    /**
     * Marks the remaining reads as abandoned without interrupting their threads: interrupting a
     * blocking smbj socket read can corrupt the shared connection (Broken pipe) for every other
     * operation on that share. The buffers are not reused afterwards, so the still-running reads
     * can't scribble on the next refill.
     */
    private fun cancelFrom(futures: List<Future<Int>>, from: Int) {
        for (i in from until futures.size) futures[i].cancel(false)
    }

    /** Reads up to [len] bytes at [fileOffset] into [buffer], looping over short reads. */
    private fun readFully(f: Smb.Handle, fileOffset: Long, buffer: ByteArray, len: Int): Int {
        var got = 0
        while (got < len) {
            val n = f.read(buffer, fileOffset + got, got, len - got)
            if (n <= 0) break
            got += n
        }
        return got
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        file?.let { runCatching { it.close() } }
        file = null
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }

    class Factory(
        private val lookup: (String) -> SmbSource?,
        private val profile: BufferProfile = BufferProfile.STANDARD,
        private val pool: ExecutorService = PLAYBACK_POOL,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = SmbDataSource(lookup, profile, pool)
    }

    companion object {
        /** Sized for the widest profile so it is shared across all open files. */
        private const val MAX_PARALLEL_READS = 8
        private const val BACKGROUND_READS = 4
        private const val READ_CHUNK_TIMEOUT_MS = 10_000L

        /** Playback and photo viewing; shared across files so playback spawns no threads per file. */
        val PLAYBACK_POOL: ExecutorService = Executors.newFixedThreadPool(MAX_PARALLEL_READS) { r ->
            Thread(r, "smb-read").apply { isDaemon = true }
        }

        /** Thumbnail/cover reads, kept separate so they can never steal playback threads. */
        val BACKGROUND_POOL: ExecutorService = Executors.newFixedThreadPool(BACKGROUND_READS) { r ->
            Thread(r, "smb-thumb").apply { isDaemon = true }
        }
    }
}

/** Process-wide counters for the stats overlay. */
object SmbStats {
    /** Bytes fetched from SMB servers since process start. */
    val bytesRead = AtomicLong()

    /** File size per opened smb:// URI, for estimating average bitrate. */
    val fileSizes = ConcurrentHashMap<String, Long>()
}
