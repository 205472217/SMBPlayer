package com.example.smbtv

import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression tests for the "IO error when the next video starts" bug: smbj treats a socket read
 * timeout as a fatal transport error, so the configured 15 s socket timeout killed a connection
 * that merely went quiet (the player loading ahead to EOF and draining its buffer), and the stale
 * session then failed the next file's open.
 *
 * Runs against a real SMB server. Set the same env vars as [SmbIntegrationTest] to enable
 * (SMB_TEST_PORT, SMB_TEST_ROOT with Movies/big.mkv, SMB_TEST_USER, SMB_TEST_PASS).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SmbSessionRecoveryTest {

    private val port = System.getenv("SMB_TEST_PORT")?.toIntOrNull()
    private val root = System.getenv("SMB_TEST_ROOT")?.let(::File)
    private val user = System.getenv("SMB_TEST_USER").orEmpty()
    private val pass = System.getenv("SMB_TEST_PASS").orEmpty()

    private lateinit var source: SmbSource
    private lateinit var big: File

    @Before
    fun setUp() {
        assumeTrue("SMB_TEST_PORT/SMB_TEST_ROOT not set", port != null && root != null)
        source = SmbSource(name = "test", host = "127.0.0.1", port = port!!, share = "media", user = user, password = pass)
        big = File(root, "Movies/big.mkv")
        assumeTrue("SMB_TEST_ROOT/Movies/big.mkv missing", big.isFile)
    }

    private fun readAll(cache: PlaybackCache, path: String, stopAfter: Int = Int.MAX_VALUE): Long {
        val ds = SmbDataSource({ source }, BufferProfile.STANDARD, SmbDataSource.PLAYBACK_POOL, cache)
        try {
            ds.open(DataSpec(smbUri(source.id, path)))
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (total < stopAfter) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                total += n
            }
            return total
        } finally {
            ds.close()
        }
    }

    @Test
    fun nextFileOpensAfterTwentySecondsOfQuiet() {
        val cache = PlaybackCache.forProfile(BufferProfile.STANDARD)
        readAll(cache, "Movies/big.mkv")
        Thread.sleep(20_000)
        // Used to fail with "DiskShare has already been closed" (ERROR_CODE_IO_UNSPECIFIED).
        readAll(cache, "Movies/big.mkv")
    }

    @Test
    fun closedShareIsReplacedForTheNextFile() {
        val cache = PlaybackCache.forProfile(BufferProfile.STANDARD)
        readAll(cache, "Movies/big.mkv")
        val sessions = Smb::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(Smb) as Map<*, *>
        val session = sessions.values.first()!!
        val share = session.javaClass.getDeclaredField("share").apply { isAccessible = true }.get(session)!!
        share.javaClass.getMethod("close").invoke(share)
        readAll(cache, "Movies/big.mkv")
    }

    @Test
    fun droppedConnectionMidFileReadsOn() {
        val cache = PlaybackCache.forProfile(BufferProfile.STANDARD)
        val ds = SmbDataSource({ source }, BufferProfile.STANDARD, SmbDataSource.PLAYBACK_POOL, cache)
        try {
            val expected = ds.open(DataSpec(smbUri(source.id, "Movies/big.mkv")))
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (total < 512 * 1024) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                total += n
            }
            val sessions = Smb::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(Smb) as Map<*, *>
            val session = sessions.values.first()!!
            val connection = session.javaClass.getDeclaredField("connection").apply { isAccessible = true }.get(session)!!
            connection.javaClass.getMethod("close").invoke(connection)
            while (true) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                total += n
            }
            check(total == expected) { "read $total of $expected bytes" }
        } finally {
            ds.close()
        }
    }
}
