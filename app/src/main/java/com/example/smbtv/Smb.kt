package com.example.smbtv

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

val VIDEO_EXTENSIONS = setOf(
    "mkv", "mp4", "m4v", "mov", "avi", "ts", "m2ts", "mpg", "mpeg", "wmv", "webm", "flv", "3gp"
)

/** Camera RAW formats; shown via the full-size JPEG preview the camera embeds in the file. */
val RAW_EXTENSIONS = setOf(
    "dng", "cr2", "cr3", "crw", "nef", "nrw", "arw", "srf", "sr2", "raf", "orf", "rw2", "rwl",
    "pef", "srw", "x3f", "3fr", "iiq", "erf", "kdc", "mrw", "mef", "mos",
)

val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif") + RAW_EXTENSIONS

fun isVideoName(name: String) = name.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS

fun isImageName(name: String) = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

/** A directory entry; [created] and [modified] are epoch milliseconds. */
class SmbEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val created: Long = 0L,
    val modified: Long = 0L,
) {
    val isVideo: Boolean get() = !isDir && isVideoName(name)
    val isImage: Boolean get() = !isDir && isImageName(name)
    val isMedia: Boolean get() = isVideo || isImage
}

/**
 * A cover image used only to illustrate its folder (e.g. "folder.jpg"), so it is hidden from the
 * browser in both list and grid mode. Any image extension counts; the name match is case-insensitive.
 */
fun SmbEntry.isHiddenFolderImage(): Boolean =
    isImage && name.substringBeforeLast('.').equals("folder", ignoreCase = true)

/**
 * Keeps one authenticated session per source and reuses it for every operation while a screen (the
 * browser, a playback session, …) is open, so listings, thumbnails and the player's repeated loads
 * never pay for a new connection. [closeAll] drops every session at once, which aborts any read
 * still in progress the instant a screen is left.
 * Paths use "/" everywhere in the app and are converted to SMB's "\" here.
 */
object Smb {
    private val client = SMBClient(
        SmbConfig.builder()
            .withTimeout(10, TimeUnit.SECONDS)
            // No socket read timeout on purpose: smbj's packet reader treats a socket timeout as a
            // fatal transport error and tears the connection down. A quiet connection (e.g. while
            // the player drains its buffer after reaching the end of a file) would be killed right
            // before the next file is opened. The request timeouts above still fail an operation
            // against an unresponsive peer when one is actually attempted.
            .withSecurityProvider(FastSecurityProvider())
            .build()
    )

    private class Session(
        val connection: Connection,
        val share: DiskShare,
        val target: String,
    ) {
        /** smbj marks the share closed as soon as the connection drops, before isConnected flips. */
        val alive: Boolean get() = connection.isConnected && share.isConnected
    }

    /** The live session per source id, reused until [closeAll]. */
    private val sessions = ConcurrentHashMap<String, Session>()

    /** One lock per source, so two callers don't both connect the first time. */
    private val locks = ConcurrentHashMap<String, Any>()

    /** Bumped by [closeAll], so a failed operation doesn't reconnect after its screen was left. */
    private val generation = AtomicLong()

    private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

    private fun session(src: SmbSource): Session {
        val target = src.targetKey()
        sessions[src.id]?.let { if (it.target == target && it.alive) return it }

        return synchronized(lockFor(src.id)) {
            sessions[src.id]?.let { if (it.target == target && it.alive) return@synchronized it }

            val old = sessions.remove(src.id)
            val conn = client.connect(src.host, src.port)
            val fresh = try {
                val auth = if (src.user.isEmpty()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(src.user, src.password.toCharArray(), src.domain)
                }
                val share = conn.authenticate(auth).connectShare(src.share) as DiskShare
                Session(conn, share, target).also { sessions[src.id] = it }
            } catch (e: Exception) {
                // Never leave a half-open socket behind: leaked sessions make the server time out
                // every later attempt.
                runCatching { conn.close() }
                throw e
            }
            old?.let(::closeQuietlyAsync)
            fresh
        }
    }

    /**
     * Closing a dead connection may block while smbj sends its logoff, so it is done off the
     * caller's thread and never under the per-source lock.
     */
    private fun closeQuietlyAsync(session: Session) {
        Thread({ runCatching { session.connection.close() } }, "smb-close").apply {
            isDaemon = true
            start()
        }
    }

    /** Drops [stale] when it is still the cached session for [src], leaving a newer one alone. */
    private fun invalidate(src: SmbSource, stale: Session) {
        if (sessions.remove(src.id, stale)) closeQuietlyAsync(stale)
    }

    /**
     * Drops the current session for [src] so the next call connects afresh. Used when a read fails
     * on what still looks like a live connection (a silently dead socket only fails on timeout;
     * smbj has not noticed yet) so reopening does not pay that timeout twice.
     */
    internal fun reset(src: SmbSource) {
        sessions.remove(src.id)?.let(::closeQuietlyAsync)
    }

    /**
     * Closes every session, aborting any SMB read or listing that is still running. The sockets
     * are closed off the caller's thread: smbj's close may block on a logoff to a dead server, and
     * this is called from UI and network callbacks.
     */
    fun closeAll() {
        generation.incrementAndGet()
        val open = sessions.values.toList()
        sessions.clear()
        open.forEach(::closeQuietlyAsync)
    }

    /** A file opened on the shared session; closing it only releases the file, not the session. */
    class Handle internal constructor(private val file: SmbFile) : Closeable {
        @Volatile
        private var closed = false

        fun read(buffer: ByteArray, fileOffset: Long, offset: Int, length: Int): Int =
            file.read(buffer, fileOffset, offset, length)

        val fileInformation get() = file.fileInformation

        override fun close() {
            if (closed) return
            closed = true
            runCatching { file.close() }
        }
    }

    /**
     * Runs [block] on the source's session. A transport-level failure (dropped connection, expired
     * session, share closed underneath) drops that session and retries once on a fresh connection,
     * so a keep-alive/idle disconnection never turns into a playback error. Genuine SMB answers
     * (file not found, access denied, …) are passed straight through.
     */
    private fun <T> withShare(src: SmbSource, block: (DiskShare) -> T): T {
        val gen = generation.get()
        val first = session(src)
        return try {
            block(first.share)
        } catch (e: Exception) {
            // No retry once closeAll() has run: that caller left the screen and wanted the
            // connection gone, not replaced by a fresh one.
            if (gen != generation.get() || !isSessionLost(e)) throw e
            invalidate(src, first)
            block(session(src).share)
        }
    }

    /** SMB statuses that mean the session or connection is gone and a fresh one may succeed. */
    private val SESSION_LOST_STATUSES = setOf(
        NtStatus.STATUS_USER_SESSION_DELETED,
        NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
        NtStatus.STATUS_CONNECTION_DISCONNECTED,
        NtStatus.STATUS_CONNECTION_RESET,
        NtStatus.STATUS_NETWORK_NAME_DELETED,
        NtStatus.STATUS_FILE_CLOSED,
    )

    /**
     * True when [error] is a transport/session failure rather than the server's verdict on the
     * operation itself. smbj wraps transport errors and "share already closed" in runtime
     * exceptions; a real SMB error answer is an [SMBApiException] with its own status.
     */
    internal fun isSessionLost(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            val api = cause as? SMBApiException
            if (api != null) return api.status in SESSION_LOST_STATUSES
            cause = cause.cause
        }
        return true
    }

    fun list(src: SmbSource, dir: String): List<SmbEntry> = withShare(src) { share ->
        share.list(dir.toSmbPath())
            .asSequence()
            .filter { !it.fileName.startsWith('.') && !it.fileName.startsWith('$') }
            .map {
                SmbEntry(
                    name = it.fileName,
                    isDir = EnumWithValue.EnumUtils.isSet(it.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY),
                    size = it.endOfFile,
                    created = it.creationTime.toEpochMillis(),
                    modified = it.lastWriteTime.toEpochMillis(),
                )
            }
            .toList()
    }

    fun openFile(src: SmbSource, path: String): Handle = withShare(src) { share ->
        Handle(
            share.openFile(
                path.toSmbPath(),
                setOf(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            )
        )
    }

    /** Size and last-write time of an optional file, or null when it can't be opened. */
    class Stat(val size: Long, val modified: Long)

    /** Outcome of probing an optional file, keeping "absent" apart from "couldn't ask". */
    sealed interface StatResult {
        data class Found(val stat: Stat) : StatResult
        data object NotFound : StatResult
        data object Unavailable : StatResult
    }

    /**
     * Size and modification time of [path], or why it couldn't be read. Used to probe optional
     * files such as a folder's cover image: a transport error is [StatResult.Unavailable] rather
     * than "missing", so callers don't cache a transient network failure as "no file".
     */
    fun probe(src: SmbSource, path: String): StatResult = try {
        StatResult.Found(withShare(src) { share -> stat(share, path) })
    } catch (e: Exception) {
        if (isNotFound(e)) StatResult.NotFound else StatResult.Unavailable
    }

    private fun isNotFound(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            val status = (cause as? SMBApiException)?.status
            if (status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND ||
                status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND ||
                status == NtStatus.STATUS_NO_SUCH_FILE
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    private fun stat(share: DiskShare, path: String): Stat {
        val file = share.openFile(
            path.toSmbPath(),
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        try {
            val info = file.fileInformation
            return Stat(info.standardInformation.endOfFile, info.basicInformation.lastWriteTime.toEpochMillis())
        } finally {
            runCatching { file.close() }
        }
    }

    private fun String.toSmbPath() = replace('/', '\\')
}

/** Connection fields that decide whether a share's settings changed (host, share or credentials). */
internal fun SmbSource.targetKey(): String =
    "$host|$port|$share|$domain|$user|$password"
