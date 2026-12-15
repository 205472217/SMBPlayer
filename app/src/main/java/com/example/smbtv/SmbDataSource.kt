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
 * server caps the size of a single read. To keep the pipe full, a refill
 * fetches [READ_AHEAD_BYTES] as [PARALLEL_READS] chunks issued concurrently.
 */
class SmbDataSource(
    private val lookup: (String) -> SmbSource?,
    private val profile: BufferProfile = BufferProfile.STANDARD,
    private val pool: ExecutorService = PLAYBACK_POOL,
) : BaseDataSource(/* isNetwork = */ true) {

    /**
     * Recently fetched blocks, newest first. ExoPlayer discards its own sample buffer on a seek,
     * so without this a backward seek would read the same bytes from SMB again. The blocks belong
     * to the media item: they survive seeks and are only dropped when another URI is opened. The
     * size is bounded, so only the last few blocks (seconds, not minutes) can be reused.
     */
    private val windows = ArrayDeque<Window>()
    private val spareWindows = ArrayDeque<ByteArray>()
    private var cachedBytes = 0
    private var cachedUri: Uri? = null

    private class Window(val start: Long, val data: ByteArray, val length: Int) {
        fun contains(position: Long) = position >= start && position < start + length
    }

    /**
     * Chunk buffers kept for the next refill. Only reused when the previous refill did not abandon
     * a chunk that could still be writing into them; otherwise a fresh set is allocated (rare).
     */
    private var reusableBuffers: Array<ByteArray>? = null

    private var file: OpenFile? = null
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L

    /**
     * One open handle and the number of parallel reads still using it. A seek or an item change
     * cancels the load and closes the data source while its refill tasks may still be reading; the
     * handle is only closed once they have finished. Closing it underneath them leaves the SMB
     * reads waiting for the full socket timeout, which fills the shared read pool and makes the
     * next load fail with an I/O error.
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
        // A data source instance serves one media item; only a different URI starts a fresh cache.
        if (cachedUri != null && cachedUri != u) clearWindows()
        cachedUri = u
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

        SmbStats.fileSizes[u.toString()] = size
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
        val f = file ?: return C.RESULT_END_OF_INPUT

        val window = try {
            // `remaining` only reaches zero at EOF, so failing to fetch data here is an error, not
            // the end of the stream. Reporting EOF would make CacheDataSource record a short file
            // length and reject every later forward seek as out of range.
            windowAt(f, position) ?: throw IOException("SMB read returned no data at $position")
        } catch (e: Exception) {
            throw if (e is IOException) e else IOException(e)
        }

        val from = (position - window.start).toInt()
        val available = window.length - from
        if (available <= 0) throw IOException("SMB read returned no data at $position")
        val n = min(min(length.toLong(), available.toLong()), remaining).toInt()
        System.arraycopy(window.data, from, buffer, offset, n)
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    /** The cached block covering [position], or a freshly fetched one, which becomes the newest. */
    private fun windowAt(f: OpenFile, position: Long): Window? {
        val cached = windows.indexOfFirst { it.contains(position) }
        if (cached >= 0) {
            val window = windows.removeAt(cached)
            windows.addFirst(window)
            return window
        }

        val data = spareWindows.removeLastOrNull() ?: ByteArray(profile.readAheadBytes)
        val length = refill(f, position, data)
        if (length <= 0) {
            spareWindows.addLast(data)
            return null
        }
        val window = Window(position, data, length)
        addWindow(window)
        return window
    }

    private fun addWindow(window: Window) {
        windows.addFirst(window)
        cachedBytes += window.data.size
        while (cachedBytes > profile.readAheadBytes * MAX_CACHED_WINDOWS && windows.size > 1) {
            val evicted = windows.removeLast()
            cachedBytes -= evicted.data.size
            if (spareWindows.size < MAX_SPARE_WINDOWS) spareWindows.addLast(evicted.data)
        }
    }

    private fun clearWindows() {
        cachedBytes = 0
        while (windows.isNotEmpty()) {
            val window = windows.removeLast()
            if (spareWindows.size < MAX_SPARE_WINDOWS) spareWindows.addLast(window.data)
        }
    }

    /**
     * Fills [dest] with the file bytes starting at [start] and returns the length of the
     * contiguous valid prefix. Chunks are fetched into their own buffers and copied in order, so
     * a slow or stuck chunk only limits how much is returned now instead of stalling the player:
     * the rest is picked up by the next refill. A timeout/failure on the very first chunk (no
     * usable bytes) and any cancellation are reported as an error, never as end of input.
     */
    private fun refill(f: OpenFile, start: Long, dest: ByteArray): Int {
        val parallel = profile.parallelReads
        val chunk = profile.readAheadBytes / parallel
        if (chunk <= 0) return 0

        val buffers = reusableBuffers?.also { reusableBuffers = null }
            ?: Array(parallel) { ByteArray(chunk) }
        val handle = f.handle
        f.addReads(parallel)
        val futures = (0 until parallel).map { i ->
            val at = i.toLong() * chunk
            pool.submit(Callable {
                try {
                    readFully(handle, start + at, buffers[i], chunk)
                } finally {
                    // The last read after a close request releases the handle, off the load thread.
                    if (f.readFinished()) runCatching { handle.close() }
                }
            })
        }

        var valid = 0
        var reusable = true
        for (i in 0 until parallel) {
            val got = try {
                futures[i].get(READ_CHUNK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                reusable = false // this chunk may still be writing into its buffer
                if (i == 0) throw IOException("SMB read timed out", e)
                break
            } catch (e: ExecutionException) {
                if (i + 1 < parallel) reusable = false
                val cause = e.cause ?: e
                if (i == 0) throw (cause as? IOException ?: IOException(cause))
                break
            } catch (e: InterruptedException) {
                // The loader interrupts the read thread on every seek. Treat it as cancellation:
                // returning a partial/empty read here would look like EOF and corrupt the cache's
                // recorded file length.
                reusable = false
                Thread.currentThread().interrupt()
                throw InterruptedIOException("SMB read interrupted")
            }
            if (got <= 0) {
                if (i == 0) throw IOException("SMB read returned no data at $start")
                reusable = false
                break
            }
            System.arraycopy(buffers[i], 0, dest, i * chunk, got)
            valid += got
            if (got < chunk) {
                if (i + 1 < parallel) reusable = false
                break
            }
        }
        if (reusable) reusableBuffers = buffers
        SmbStats.bytesRead.addAndGet(valid.toLong())
        return valid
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
        file?.let { f ->
            // If parallel reads are still running, the last one closes the handle instead.
            if (f.requestClose()) runCatching { f.handle.close() }
        }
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

        /** Retained read-ahead blocks per media item, i.e. readAheadBytes times this many bytes. */
        private const val MAX_CACHED_WINDOWS = 4

        /** Evicted blocks kept for reuse by the next fetch, so seeks don't allocate every time. */
        private const val MAX_SPARE_WINDOWS = 2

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
