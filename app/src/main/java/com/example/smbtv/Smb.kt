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
            .withSoTimeout(15, TimeUnit.SECONDS)
            .withSecurityProvider(FastSecurityProvider())
            .build()
    )

    private class Session(
        val connection: Connection,
        val share: DiskShare,
        val target: String,
    )

    /** The live session per source id, reused until [closeAll]. */
    private val sessions = ConcurrentHashMap<String, Session>()

    /** One lock per source, so two callers don't both connect the first time. */
    private val locks = ConcurrentHashMap<String, Any>()

    private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

    private fun session(src: SmbSource): Session {
        val target = src.targetKey()
        sessions[src.id]?.let { if (it.target == target && it.connection.isConnected) return it }

        return synchronized(lockFor(src.id)) {
            sessions[src.id]?.let { if (it.target == target && it.connection.isConnected) return@synchronized it }

            val old = sessions.remove(src.id)
            val conn = client.connect(src.host, src.port)
            try {
                val auth = if (src.user.isEmpty()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(src.user, src.password.toCharArray(), src.domain)
                }
                val share = conn.authenticate(auth).connectShare(src.share) as DiskShare
                val fresh = Session(conn, share, target)
                sessions[src.id] = fresh
                old?.let { runCatching { it.connection.close() } }
                fresh
            } catch (e: Exception) {
                // Never leave a half-open socket behind: leaked sessions make the server time out
                // every later attempt.
                runCatching { conn.close() }
                throw e
            }
        }
    }

    /** Closes every session, aborting any SMB read or listing that is still running. */
    fun closeAll() {
        val open = sessions.values.toList()
        sessions.clear()
        open.forEach { runCatching { it.connection.close() } }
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

    private fun <T> withShare(src: SmbSource, block: (DiskShare) -> T): T = block(session(src).share)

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

    fun openFile(src: SmbSource, path: String): Handle {
        val file = session(src).share.openFile(
            path.toSmbPath(),
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        return Handle(file)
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
