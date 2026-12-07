package com.example.smbtv

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
 * Keeps one authenticated connection per share and reuses it for listing and reading.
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

    private class Link(
        val connection: Connection,
        val share: DiskShare,
        val target: String,
        val generation: Int,
    )

    private val links = ConcurrentHashMap<String, Link>()

    /** One lock per share, so connecting to source A never blocks operations on source B. */
    private val locks = ConcurrentHashMap<String, Any>()

    /**
     * Bumped by [invalidateAll]. A connection made while the network is changing keeps the old
     * generation and is therefore discarded instead of being reused.
     */
    @Volatile
    private var generation = 0

    private fun lockFor(id: String): Any = locks.computeIfAbsent(id) { Any() }

    private fun share(src: SmbSource, reconnect: Boolean): DiskShare {
        val target = src.targetKey()
        val current = generation
        links[src.id]?.let { link ->
            // Reuse only when the connection is alive AND still points at the same server/share
            // with the same credentials; editing a share must not keep using the old connection.
            if (!reconnect && link.generation == current && link.target == target && link.connection.isConnected) {
                return link.share
            }
        }

        // Only this share's lock is held while connecting, and only for this share's callers; an
        // in-flight stream keeps using its already-open file handle regardless of this lock.
        return synchronized(lockFor(src.id)) {
            val now = generation
            links[src.id]?.let { link ->
                if (!reconnect && link.generation == now && link.target == target && link.connection.isConnected) {
                    return@synchronized link.share
                }
            }
            val old = links.remove(src.id)
            val conn = client.connect(src.host, src.port)
            try {
                val auth = if (src.user.isEmpty()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(src.user, src.password.toCharArray(), src.domain)
                }
                val share = conn.authenticate(auth).connectShare(src.share) as DiskShare
                links[src.id] = Link(conn, share, target, now)
                old?.let { runCatching { it.connection.close() } }
                share
            } catch (e: Exception) {
                // Never leave a half-open socket behind: leaked sessions make the server time out
                // every later attempt, which is exactly the "fixed the details but still fails" case.
                runCatching { conn.close() }
                throw e
            }
        }
    }

    /** Drops the cached connection for [id] so the next operation connects with the new details. */
    fun invalidate(id: String) {
        synchronized(lockFor(id)) {
            links.remove(id)?.let { runCatching { it.connection.close() } }
        }
    }

    /** Drops every cached connection (used when the device's network changes). */
    fun invalidateAll() {
        generation++
        val stale = links.values.toList()
        links.clear()
        stale.forEach { runCatching { it.connection.close() } }
    }

    /**
     * Runs [block] on a live share. A transport error drops the connection and retries once, but
     * a meaningful SMB status (not found, access denied, wrong password, …) is thrown as-is so a
     * missing folder or bad login fails fast instead of forcing a slow reconnect cycle.
     */
    private fun <T> withShare(src: SmbSource, block: (DiskShare) -> T): T =
        try {
            block(share(src, reconnect = false))
        } catch (e: Exception) {
            if (!isRetryable(e)) throw e
            block(share(src, reconnect = true))
        }

    private fun isRetryable(error: Throwable): Boolean {
        var api: SMBApiException? = null
        var cause: Throwable? = error
        while (cause != null) {
            when (cause) {
                is TransportException, is SocketException, is SocketTimeoutException,
                is EOFException, is TimeoutException -> return true
                is SMBApiException -> api = cause
            }
            cause = cause.cause
        }
        val status = api?.status ?: return true
        return status == NtStatus.STATUS_NETWORK_NAME_DELETED ||
            status == NtStatus.STATUS_USER_SESSION_DELETED ||
            status == NtStatus.STATUS_NETWORK_SESSION_EXPIRED ||
            status == NtStatus.STATUS_CONNECTION_DISCONNECTED ||
            status == NtStatus.STATUS_CONNECTION_RESET ||
            status == NtStatus.STATUS_IO_TIMEOUT ||
            status == NtStatus.STATUS_FILE_CLOSED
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

    fun openFile(src: SmbSource, path: String): SmbFile = withShare(src) { share ->
        share.openFile(
            path.toSmbPath(),
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
    }

    /** Size and last-write time of an optional file, or null when it can't be opened. */
    class Stat(val size: Long, val modified: Long)

    /**
     * Size and modification time of [path], or null when it can't be opened (missing, no
     * permission, …). Used to probe optional files such as a folder's cover image. Transport
     * errors get one reconnect; a plain "not found" returns null immediately.
     */
    fun statOrNull(src: SmbSource, path: String): Stat? = try {
        withShare(src) { share -> stat(share, path) }
    } catch (e: Exception) {
        null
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

/** Connection fields that decide which server/share a cached SMB session belongs to. */
internal fun SmbSource.targetKey(): String =
    "$host|$port|$share|$domain|$user|$password"
