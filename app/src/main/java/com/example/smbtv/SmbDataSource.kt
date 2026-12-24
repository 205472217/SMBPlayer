package com.example.smbtv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Streams SMB files straight into ExoPlayer with random access, so seeking
 * works without downloading the file first.
 *
 * SMB reads are latency-bound: each request is a network round trip and the
 * server caps the size of a single read. To keep the pipe full, a miss in the
 * playback cache fetches up to [BufferProfile.parallelReads] blocks of
 * [BufferProfile.readAheadBytes] at once. Only blocks that actually lie inside
 * the file are ever requested, so the end of a file never sends the server
 * reads past EOF.
 */
class SmbDataSource(
    private val lookup: (String) -> SmbSource?,
    private val profile: BufferProfile = BufferProfile.STANDARD,
    private val pool: ExecutorService = PLAYBACK_POOL,
    private val cache: PlaybackCache = PlaybackCache.forProfile(profile),
) : BaseDataSource(/* isNetwork = */ true) {

    private var file: OpenFile? = null
    private var uri: Uri? = null
    private var cacheKey: String? = null
    /** Source and path of the open file, kept so a dropped SMB connection can be reopened. */
    private var smbSource: SmbSource? = null
    private var filePath: String? = null
    private var fileSize = 0L
    private var position = 0L
    private var remaining = 0L

    /**
     * One open handle and the number of parallel reads still using it. A seek or an item change
     * cancels the load and closes the data source while its read tasks may still be running; the
     * handle is only closed once they have finished, so a late task never reads a closed handle.
     */
    private class OpenFile(val handle: Smb.Handle) {
        private var pendingReads = 0
        private var closeRequested = false

        @Synchronized
        fun addReads(count: Int) {
            pendingReads += count
        }

        /** True when this was the last pending read and a close had been requested. */
        @Synchronized
        fun readFinished(): Boolean {
            pendingReads--
            if (pendingReads == 0 && closeRequested) {
                closeRequested = false
                return true
            }
            return false
        }

        /** True when the handle can be closed now, false when the last pending read will close it. */
        @Synchronized
        fun requestClose(): Boolean {
            if (pendingReads > 0) {
                closeRequested = true
                return false
            }
            return true
        }
    }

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
        file = OpenFile(f)
        uri = u
        smbSource = src
        filePath = path
        fileSize = size
        val key = u.toString()
        cacheKey = key
        // A different media item drops the previous item's blocks; seeking within the same item
        // keeps them, so going back to a watched part is served from memory.
        cache.select(key)

        SmbStats.fileSizes[key] = size
        position = dataSpec.position
        // Never promise bytes the file does not have: a stale/oversized request must end at EOF.
        val available = (size - position).coerceAtLeast(0L)
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) min(dataSpec.length, available) else available

        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val f = file ?: throw IOException("SMB data source is not open")
        val key = cacheKey ?: throw IOException("SMB data source is not open")

        // `remaining` only reaches zero at EOF, so failing to fetch data here is an error, not
        // the end of the stream.
        val blockIndex = position / cache.blockSize
        val block = cache.get(key, blockIndex) ?: fetchWithReconnect(f, key, blockIndex)

        val from = (position - blockIndex * cache.blockSize).toInt()
        val available = block.size - from
        if (available <= 0) throw IOException("SMB read returned no data at $position")
        val n = min(min(length.toLong(), available.toLong()), remaining).toInt()
        System.arraycopy(block, from, buffer, offset, n)
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    /**
     * Fetches a window, and if the failure means the SMB session/connection is gone (a dropped
     * Wi-Fi link, a server that closed an idle session), opens a fresh handle and tries once more
     * instead of failing playback. A server verdict such as "access denied" is passed on as is.
     */
    private fun fetchWithReconnect(f: OpenFile, key: String, blockIndex: Long): ByteArray {
        return try {
            fetchWindow(f, key, blockIndex)
        } catch (e: Exception) {
            val failure = if (e is IOException) e else IOException(e)
            if (!Smb.isSessionLost(failure)) throw failure
            val fresh = try {
                reopen(f)
            } catch (reopenError: Exception) {
                throw if (reopenError is IOException) reopenError else IOException(reopenError)
            }
            try {
                fetchWindow(fresh, key, blockIndex)
            } catch (e2: Exception) {
                throw if (e2 is IOException) e2 else IOException(e2)
            }
        }
    }

    /**
     * Replaces [old] with a handle on a fresh SMB session. Reads still running on the old handle
     * finish on it (and close it) before it is released, so none of them is cut off underneath.
     */
    private fun reopen(old: OpenFile): OpenFile {
        val src = smbSource ?: throw IOException("Unknown SMB source")
        val path = filePath ?: throw IOException("SMB data source is not open")
        // This read already failed on the current session; force a new connection rather than
        // reopening on a socket that may be half-open.
        Smb.reset(src)
        val fresh = OpenFile(Smb.openFile(src, path))
        file = fresh
        if (old.requestClose()) runCatching { old.handle.close() }
        return fresh
    }

    /**
     * Fetches the block at [blockIndex] together with the following blocks into the cache and
     * returns the requested block. The read range is clamped to the file size, so no chunk is
     * ever requested past EOF. Blocks are inserted only after their read returned all expected
     * bytes; a slow or failed later block never prevents the earlier ones from being used.
     */
    private fun fetchWindow(f: OpenFile, key: String, blockIndex: Long): ByteArray {
        val blockSize = cache.blockSize
        val start = blockIndex * blockSize
        if (start >= fileSize) throw IOException("SMB read past end of file at $start")

        val parallel = profile.parallelReads.coerceAtLeast(1)
        val windowBlocks = min(
            parallel.toLong(),
            (fileSize - start + blockSize - 1) / blockSize,
        ).toInt().coerceAtLeast(1)

        val handle = f.handle
        f.addReads(windowBlocks)
        val buffers = Array(windowBlocks) { i ->
            val at = start + i.toLong() * blockSize
            ByteArray(min(blockSize.toLong(), fileSize - at).toInt())
        }
        val futures = (0 until windowBlocks).map { i ->
            val at = start + i.toLong() * blockSize
            val dest = buffers[i]
            pool.submit(Callable {
                try {
                    readFully(handle, at, dest)
                } finally {
                    // The last read after a close request releases the handle, off the load thread.
                    if (f.readFinished()) runCatching { handle.close() }
                }
            })
        }

        for (i in 0 until windowBlocks) {
            val got = try {
                futures[i].get(READ_CHUNK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                if (i == 0) throw IOException("SMB read timed out at $start", e)
                break
            } catch (e: ExecutionException) {
                val cause = e.cause ?: e
                if (i == 0) throw (cause as? IOException ?: IOException(cause))
                break
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("SMB read interrupted")
            }
            if (got < buffers[i].size) {
                // `remaining` says this range exists, so a short read is an error for the block we
                // need now; later blocks are simply left unfilled and fetched again on demand.
                if (i == 0) throw IOException("SMB read returned no data at $start")
                break
            }
            cache.put(key, blockIndex + i, buffers[i])
            SmbStats.bytesRead.addAndGet(got.toLong())
        }
        return cache.get(key, blockIndex) ?: buffers[0]
    }

    /** Reads exactly [buffer].size bytes at [fileOffset] into [buffer], looping over short reads. */
    private fun readFully(f: Smb.Handle, fileOffset: Long, buffer: ByteArray): Int {
        var got = 0
        while (got < buffer.size) {
            val n = f.read(buffer, fileOffset + got, got, buffer.size - got)
            if (n <= 0) break
            got += n
        }
        return got
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        file?.let { f ->
            // If parallel reads are still running, the last one closes the handle instead.
            if (f.requestClose()) runCatching { f.handle.close() }
        }
        file = null
        cacheKey = null
        smbSource = null
        filePath = null
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }

    class Factory(
        private val lookup: (String) -> SmbSource?,
        private val profile: BufferProfile = BufferProfile.STANDARD,
        private val pool: ExecutorService = PLAYBACK_POOL,
        private val cache: PlaybackCache = PlaybackCache.forProfile(profile),
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = SmbDataSource(lookup, profile, pool, cache)
    }

    companion object {
        /** Largest profile's parallel reads; a refill uses at most this many tasks. */
        private const val MAX_PARALLEL_READS = 8
        private const val BACKGROUND_READS = 4
        private const val READ_CHUNK_TIMEOUT_MS = 10_000L

        /**
         * Playback and photo viewing, shared across files so playback spawns no threads per file.
         * Twice the largest refill width, so a slow read left over from a seek can never take
         * every thread away from the next load.
         */
        val PLAYBACK_POOL: ExecutorService = Executors.newFixedThreadPool(MAX_PARALLEL_READS * 2) { r ->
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
