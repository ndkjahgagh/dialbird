package com.dialbird.app.recording

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val GROWING_POLL_INTERVAL_MS = 250L
// Tolerate long upstream provider stalls while capture remains ACTIVE; close() cancels immediately.
private const val MAX_GROWING_STALL_MS = 10L * 60_000L

/**
 * Waits one poll step while a growing DVR capture is active, returning elapsed wait ms or -1L if interrupted.
 */
private fun awaitGrowingDataPoll(
    waitLock: Object,
    shouldWait: () -> Boolean,
): Long {
    val stepStart = System.nanoTime()
    synchronized(waitLock) {
        if (shouldWait()) {
            try {
                waitLock.wait(GROWING_POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return -1L
            }
        }
    }
    return ((System.nanoTime() - stepStart) / 1_000_000L).coerceAtLeast(GROWING_POLL_INTERVAL_MS)
}

internal fun isRunningOnAndroidMainThread(): Boolean = runCatching {
    Looper.getMainLooper()?.let { Looper.myLooper() === it } == true
}.getOrDefault(false)

fun SmbRecordingStorage.buildSmbUri(relativePath: String): Uri? {
    val clean = sanitizeRelativeFilePath(relativePath) ?: return null
    val builder = Uri.Builder()
        .scheme(SmbRecordingStorage.SMB_URI_SCHEME)
        .authority(SmbRecordingStorage.SMB_URI_AUTHORITY)
    for (seg in clean.split('\\')) {
        if (seg.isNotEmpty()) builder.appendPath(seg)
    }
    return builder.build()
}

fun SmbRecordingStorage.parseSmbRelativePath(uri: Uri?): String? {
    if (uri == null || !uri.scheme.equals(SmbRecordingStorage.SMB_URI_SCHEME, ignoreCase = true)) return null
    val segments = uri.pathSegments
    if (segments.isEmpty()) return null
    return sanitizeRelativeFilePath(segments.joinToString("\\"))
}

@UnstableApi
class SmbMedia3DataSource(
    private val configProvider: () -> SmbDvrConfig,
    private val relativePath: String? = null,
    private val expectedTargetId: String? = null,
    private val isGrowingProvider: () -> Boolean = { false },
) : BaseDataSource(/* isNetwork = */ true) {

    constructor(config: SmbDvrConfig, relativePath: String) : this({ config }, relativePath)

    private var currentUri: Uri? = null
    private var readHandle: SmbRecordingStorageBase.ReadHandle? = null
    private var currentOffset: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        currentUri = dataSpec.uri
        val targetPath = relativePath?.takeIf { it.isNotBlank() }
            ?: SmbRecordingStorage.parseSmbRelativePath(dataSpec.uri)
            ?: throw IOException("Missing SMB recording path")
        val cfg = configProvider()
        if (!expectedTargetId.isNullOrBlank()) {
            val actualTarget = SmbRecordingStorage.computeTargetId(cfg)
            if (actualTarget != expectedTargetId) {
                throw IOException("SMB target changed since recording was created")
            }
        }
        if (isRunningOnAndroidMainThread()) {
            throw IOException("SMB I/O must not run on the main thread")
        }
        val handle = SmbRecordingStorage.openReadSession(cfg, targetPath)
        val fileLen = handle.fileLength
        if (dataSpec.position < 0L || (fileLen >= 0L && dataSpec.position > fileLen)) {
            handle.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        readHandle = handle
        currentOffset = dataSpec.position
        openedGrowing = isGrowingProvider() && dataSpec.length == C.LENGTH_UNSET.toLong()
        bytesRemaining = when {
            openedGrowing -> C.LENGTH_UNSET.toLong()
            dataSpec.length != C.LENGTH_UNSET.toLong() && fileLen >= 0L ->
                minOf(dataSpec.length, (fileLen - currentOffset).coerceAtLeast(0L))
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            fileLen >= 0L -> (fileLen - currentOffset).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val handle = readHandle ?: throw IOException("SMB data source is not open")
        var stallWaitedMs = 0L
        while (!closedFlag) {
            val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                length
            } else {
                minOf(length.toLong(), bytesRemaining).toInt()
            }
            val bytesRead = try {
                handle.file.read(buffer, currentOffset, offset, toRead)
            } catch (e: SMBApiException) {
                if (e.status == NtStatus.STATUS_END_OF_FILE) {
                    0
                } else {
                    throw IOException("SMB read error", e)
                }
            } catch (e: Exception) {
                if (closedFlag) return C.RESULT_END_OF_INPUT
                if (e is IOException) throw e
                throw IOException("SMB read error", e)
            }
            if (bytesRead > 0) {
                currentOffset += bytesRead.toLong()
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - bytesRead.toLong()).coerceAtLeast(0L)
                }
                bytesTransferred(bytesRead)
                return bytesRead
            }
            if (!openedGrowing || !isGrowingProvider() || closedFlag || stallWaitedMs >= MAX_GROWING_STALL_MS) {
                return C.RESULT_END_OF_INPUT
            }
            val elapsedMs = awaitGrowingDataPoll(waitLock) { !closedFlag && isGrowingProvider() }
            if (elapsedMs < 0L) return C.RESULT_END_OF_INPUT
            stallWaitedMs += elapsedMs
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        closedFlag = true
        synchronized(waitLock) { waitLock.notifyAll() }
        currentUri = null
        val handle = readHandle
        readHandle = null
        runCatching { handle?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

}

@UnstableApi
class SmbDataSourceFactory(
    private val configProvider: () -> SmbDvrConfig,
    private val relativePath: String? = null,
    private val expectedTargetId: String? = null,
    private val isGrowingProvider: () -> Boolean = { false },
) : DataSource.Factory {
    constructor(config: SmbDvrConfig, relativePath: String? = null) : this({ config }, relativePath)

    override fun createDataSource(): DataSource = SmbMedia3DataSource(
        configProvider = configProvider,
        relativePath = relativePath,
        expectedTargetId = expectedTargetId,
        isGrowingProvider = isGrowingProvider,
    )
}

@UnstableApi
internal class GrowingFileDataSource(
    private val isGrowingProvider: () -> Boolean,
) : BaseDataSource(/* isNetwork = */ false) {
    private var currentUri: Uri? = null
    private var raf: RandomAccessFile? = null
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        currentUri = dataSpec.uri
        val path = dataSpec.uri.path ?: throw IOException("Missing local recording path")
        val file = File(path)
        val handle = RandomAccessFile(file, "r")
        val len = try {
            val fileLen = handle.length()
            if (dataSpec.position < 0L || dataSpec.position > fileLen) {
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            handle.seek(dataSpec.position)
            fileLen
        } catch (t: Throwable) {
            runCatching { handle.close() }
            throw t
        }
        raf = handle
        openedGrowing = isGrowingProvider() && dataSpec.length == C.LENGTH_UNSET.toLong()
        bytesRemaining = when {
            openedGrowing -> C.LENGTH_UNSET.toLong()
            dataSpec.length != C.LENGTH_UNSET.toLong() -> minOf(dataSpec.length, (len - dataSpec.position).coerceAtLeast(0L))
            else -> (len - dataSpec.position).coerceAtLeast(0L)
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val handle = raf ?: throw IOException("Growing file data source is not open")
        var stallWaitedMs = 0L
        while (!closedFlag) {
            val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length
            else minOf(length.toLong(), bytesRemaining).toInt()
            val n = handle.read(buffer, offset, toRead)
            if (n > 0) {
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - n.toLong()).coerceAtLeast(0L)
                }
                bytesTransferred(n)
                return n
            }
            if (!openedGrowing || !isGrowingProvider() || closedFlag || stallWaitedMs >= MAX_GROWING_STALL_MS) {
                return C.RESULT_END_OF_INPUT
            }
            if (!SavedRecordingDataSourceFactory.isAppendableProgressiveTsFile(currentUri?.path)) {
                // Capture rotated to a newer part (e.g. stream-1.ts); drain any final flushed bytes and return EOF immediately.
                val finalRead = handle.read(buffer, offset, toRead)
                if (finalRead > 0) {
                    if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                        bytesRemaining = (bytesRemaining - finalRead.toLong()).coerceAtLeast(0L)
                    }
                    bytesTransferred(finalRead)
                    return finalRead
                }
                return C.RESULT_END_OF_INPUT
            }
            val elapsedMs = awaitGrowingDataPoll(waitLock) { !closedFlag && isGrowingProvider() }
            if (elapsedMs < 0L) return C.RESULT_END_OF_INPUT
            stallWaitedMs += elapsedMs
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        closedFlag = true
        synchronized(waitLock) { waitLock.notifyAll() }
        currentUri = null
        val handle = raf
        raf = null
        runCatching { handle?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

}

@UnstableApi
internal class GrowingSafDataSource(
    private val context: Context,
    private val isGrowingProvider: () -> Boolean,
) : BaseDataSource(/* isNetwork = */ false) {
    private var currentUri: Uri? = null
    private var pfd: android.os.ParcelFileDescriptor? = null
    private var input: FileInputStream? = null
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        currentUri = dataSpec.uri
        val descriptor = context.contentResolver.openFileDescriptor(dataSpec.uri, "r")
            ?: throw IOException("Unable to open SAF recording descriptor")
        val fis = FileInputStream(descriptor.fileDescriptor)
        if (dataSpec.position > 0L) {
            try {
                fis.channel.position(dataSpec.position)
            } catch (e: Exception) {
                runCatching { fis.close() }
                runCatching { descriptor.close() }
                throw IOException("Unable to seek SAF recording descriptor", e)
            }
        }
        pfd = descriptor
        input = fis
        openedGrowing = isGrowingProvider() && dataSpec.length == C.LENGTH_UNSET.toLong()
        bytesRemaining = when {
            openedGrowing -> C.LENGTH_UNSET.toLong()
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            descriptor.statSize >= 0L -> (descriptor.statSize - dataSpec.position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val stream = input ?: throw IOException("SAF data source is not open")
        var stallWaitedMs = 0L
        while (!closedFlag) {
            val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length
            else minOf(length.toLong(), bytesRemaining).toInt()
            val n = stream.read(buffer, offset, toRead)
            if (n > 0) {
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining = (bytesRemaining - n.toLong()).coerceAtLeast(0L)
                }
                bytesTransferred(n)
                return n
            }
            if (!openedGrowing || !isGrowingProvider() || closedFlag || stallWaitedMs >= MAX_GROWING_STALL_MS) {
                return C.RESULT_END_OF_INPUT
            }
            val elapsedMs = awaitGrowingDataPoll(waitLock) { !closedFlag && isGrowingProvider() }
            if (elapsedMs < 0L) return C.RESULT_END_OF_INPUT
            stallWaitedMs += elapsedMs
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        closedFlag = true
        synchronized(waitLock) { waitLock.notifyAll() }
        currentUri = null
        val s = input
        val d = pfd
        input = null
        pfd = null
        runCatching { s?.close() }
        runCatching { d?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

}

/**
 * Routes `smb://` URIs to [smbDataSourceFactory], actively growing local/SAF `.ts` captures to
 * growing-aware data sources, and all other URIs (including HLS `.m3u8` and completed files) to
 * Media3's [DefaultDataSource].
 */
@UnstableApi
class SavedRecordingDataSourceFactory(
    private val context: Context,
    private val smbDataSourceFactory: DataSource.Factory? = null,
    private val isGrowingProvider: () -> Boolean = { false },
    private val httpDataSourceFactory: DataSource.Factory? = null,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = RoutingDataSource(
        appContext = context.applicationContext,
        defaultSource = DefaultDataSource.Factory(context.applicationContext).createDataSource(),
        smbSourceFactory = smbDataSourceFactory,
        isGrowingProvider = isGrowingProvider,
        httpSourceFactory = httpDataSourceFactory,
    )

    private class RoutingDataSource(
        private val appContext: Context,
        private val defaultSource: DataSource,
        private val smbSourceFactory: DataSource.Factory?,
        private val isGrowingProvider: () -> Boolean,
        private val httpSourceFactory: DataSource.Factory?,
    ) : DataSource {
        private val transferListeners = mutableListOf<TransferListener>()
        private var smbSource: DataSource? = null
        private var httpSource: DataSource? = null
        private var growingFileSource: DataSource? = null
        private var growingSafSource: DataSource? = null
        private var activeSource: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            transferListeners.add(transferListener)
            defaultSource.addTransferListener(transferListener)
            smbSource?.addTransferListener(transferListener)
            httpSource?.addTransferListener(transferListener)
            growingFileSource?.addTransferListener(transferListener)
            growingSafSource?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val scheme = dataSpec.uri.scheme
            val target = when {
                scheme.equals(SmbRecordingStorage.SMB_URI_SCHEME, ignoreCase = true) -> {
                    val factory = smbSourceFactory ?: throw IOException("SMB playback source is unavailable")
                    smbSource ?: factory.createDataSource().also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        smbSource = created
                    }
                }
                (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) -> {
                    val factory = httpSourceFactory
                        ?: throw IOException("Remote HTTP URI disallowed for local recording")
                    httpSource ?: factory.createDataSource().also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        httpSource = created
                    }
                }
                isGrowingProvider() &&
                    scheme.equals("file", ignoreCase = true) &&
                    isAppendableProgressiveTsFile(dataSpec.uri.path) -> {
                    growingFileSource ?: GrowingFileDataSource(isGrowingProvider).also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        growingFileSource = created
                    }
                }
                isGrowingProvider() && scheme.equals("content", ignoreCase = true) -> {
                    growingSafSource ?: GrowingSafDataSource(appContext, isGrowingProvider).also { created ->
                        transferListeners.forEach(created::addTransferListener)
                        growingSafSource = created
                    }
                }
                else -> defaultSource
            }
            activeSource = target
            return target.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            activeSource?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = activeSource?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeSource?.responseHeaders ?: emptyMap()

        override fun close() {
            val cur = activeSource
            activeSource = null
            cur?.close()
        }
    }

    companion object {
        private val PROGRESSIVE_CAPTURE_TS_RE = Regex("""^stream(?:-\d+)?\.ts$""", RegexOption.IGNORE_CASE)

        /**
         * Returns true ONLY for appendable progressive capture files (`stream.ts`, `stream-1.ts`, ...),
         * excluding completed HLS segments (`seg-*.ts`, `index-*.ts`) and closed earlier rotation parts
         * so HLS segment playback never stalls waiting for EOF appends.
         */
        internal fun isAppendableProgressiveTsFile(path: String?): Boolean {
            if (path.isNullOrBlank()) return false
            val file = File(path)
            val name = file.name
            if (!PROGRESSIVE_CAPTURE_TS_RE.matches(name)) return false
            val parent = file.parentFile ?: return true
            // Detect failover / TS<->HLS / restart rotation into a newer non-empty session-<k>/ directory.
            val grandParent = parent.parentFile
            val isSessionDir = parent.name.startsWith("session-") && grandParent != null
            val sessionRoot = if (isSessionDir && grandParent != null) grandParent else parent
            val currentSessionIdx = if (isSessionDir) parent.name.removePrefix("session-").toIntOrNull() ?: 0 else 0
            val hasNewerSession = sessionRoot.listFiles().orEmpty().any { dir ->
                dir.isDirectory && dir.name.startsWith("session-") &&
                    (dir.name.removePrefix("session-").toIntOrNull() ?: 0) > currentSessionIdx &&
                    dir.listFiles()?.isNotEmpty() == true
            }
            if (hasNewerSession) return false
            val siblings = parent.listFiles { f -> f.isFile && PROGRESSIVE_CAPTURE_TS_RE.matches(f.name) }.orEmpty()
            if (siblings.size <= 1) return true
            val latest = siblings.maxByOrNull { partIndexFromName(it.name) } ?: return true
            return latest.name.equals(name, ignoreCase = true)
        }

        private fun partIndexFromName(name: String): Int {
            val base = name.substringBeforeLast('.', name)
            val dash = base.lastIndexOf('-')
            return if (dash >= 0) base.substring(dash + 1).toIntOrNull() ?: 0 else 0
        }
    }
}


/**
 * Safe builder/parser for generalized read-only LAN SMB3 URIs (`plexsmb://shareName/relative/path`).
 * Strictly rejects path traversal (`..`, `.`), NUL/control characters, Windows drive letters (`C:`),
 * and forbidden SMB characters before any share or file is opened.
 */
object PlexSmbUri {
    const val SCHEME: String = "plexsmb"
    private val FORBIDDEN_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
    private val DRIVE_LETTER_PREFIX = Regex("""^[A-Za-z]:.*""")
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

    data class Parsed(
        val shareName: String,
        val relativePath: String,
    ) {
        val unixRelativePath: String
            get() = relativePath.replace('\\', '/')
    }

    data class ParsedAnySmb(
        val shareName: String,
        val relativePath: String,
        val hostOverride: String? = null,
        val isDvrAuthority: Boolean = false,
    )

    fun isPlexSmbUri(uriString: String?): Boolean =
        uriString != null && uriString.startsWith("$SCHEME://", ignoreCase = true)

    fun isPlexSmbUri(uri: Uri?): Boolean =
        uri != null && uri.scheme.equals(SCHEME, ignoreCase = true)

    fun isAnySmbUri(uriString: String?): Boolean =
        uriString != null && (
            uriString.startsWith("$SCHEME://", ignoreCase = true) ||
                uriString.startsWith("${SmbRecordingStorage.SMB_URI_SCHEME}://", ignoreCase = true)
            )

    fun isAnySmbUri(uri: Uri?): Boolean =
        uri != null && (
            uri.scheme.equals(SCHEME, ignoreCase = true) ||
                uri.scheme.equals(SmbRecordingStorage.SMB_URI_SCHEME, ignoreCase = true)
            )

    fun parseAnySmbUri(uriString: String?): ParsedAnySmb? {
        if (uriString.isNullOrBlank()) return null
        parse(uriString)?.let { plex ->
            return ParsedAnySmb(
                shareName = plex.shareName,
                relativePath = plex.relativePath,
                hostOverride = null,
                isDvrAuthority = false,
            )
        }
        if (uriString.any { it.code < 0x20 || it == '\u007F' }) return null
        val smbPrefix = "${SmbRecordingStorage.SMB_URI_SCHEME}://"
        if (!uriString.startsWith(smbPrefix, ignoreCase = true)) return null
        val afterScheme = uriString.substring(smbPrefix.length)
            .substringBefore('?')
            .substringBefore('#')
        val firstSlash = afterScheme.indexOf('/')
        if (firstSlash <= 0) return null
        val rawHost = afterScheme.substring(0, firstSlash).trim()
        val rest = afterScheme.substring(firstSlash + 1)
        if (rawHost.isEmpty() || rest.isEmpty() || '\\' in rawHost || '@' in rawHost) return null
        val decodedHost = decodePercentUtf8(rawHost)?.trim().orEmpty()
        if (decodedHost.isEmpty()) return null

        val rawSegments = rest.split('/')
        val decodedSegments = ArrayList<String>(rawSegments.size)
        for (rawSeg in rawSegments) {
            if (rawSeg.isEmpty()) continue
            val decoded = decodePercentUtf8(rawSeg) ?: return null
            if ('\\' in decoded || '/' in decoded) return null
            decodedSegments.add(decoded)
        }
        if (decodedSegments.isEmpty()) return null

        if (decodedHost.equals(SmbRecordingStorage.SMB_URI_AUTHORITY, ignoreCase = true)) {
            val cleanSegments = validateSegments(decodedSegments) ?: return null
            return ParsedAnySmb(
                shareName = "",
                relativePath = cleanSegments.joinToString("\\"),
                hostOverride = null,
                isDvrAuthority = true,
            )
        }

        if (decodedSegments.size < 2) return null
        val cleanShare = sanitizeShare(decodedSegments[0]) ?: return null
        val cleanSegments = validateSegments(decodedSegments.drop(1)) ?: return null
        return ParsedAnySmb(
            shareName = cleanShare,
            relativePath = cleanSegments.joinToString("\\"),
            hostOverride = decodedHost,
            isDvrAuthority = false,
        )
    }

    fun build(shareName: String, relativePath: String): String? {
        val cleanShare = sanitizeShare(shareName) ?: return null
        val cleanSegments = sanitizeRelativeSegments(relativePath) ?: return null
        val encodedShare = encodeRfc3986Segment(cleanShare)
        val encodedPath = cleanSegments.joinToString("/") { encodeRfc3986Segment(it) }
        return "$SCHEME://$encodedShare/$encodedPath"
    }

    fun parse(uriString: String?): Parsed? {
        if (uriString.isNullOrBlank()) return null
        if (uriString.any { it.code < 0x20 || it == '\u007F' }) return null
        if (!uriString.startsWith("$SCHEME://", ignoreCase = true)) return null
        val afterScheme = uriString.substring(SCHEME.length + 3)
            .substringBefore('?')
            .substringBefore('#')
        val slashIdx = afterScheme.indexOf('/')
        if (slashIdx <= 0) return null
        val rawShare = afterScheme.substring(0, slashIdx)
        val rawPath = afterScheme.substring(slashIdx + 1)
        if (rawShare.isEmpty() || rawPath.isEmpty()) return null
        if ('\\' in rawShare || '@' in rawShare) return null

        val decodedShare = decodePercentUtf8(rawShare) ?: return null
        val cleanShare = sanitizeShare(decodedShare) ?: return null

        val rawSegments = rawPath.split('/')
        val decodedSegments = ArrayList<String>(rawSegments.size)
        for (rawSeg in rawSegments) {
            if (rawSeg.isEmpty()) continue
            val decoded = decodePercentUtf8(rawSeg) ?: return null
            if ('\\' in decoded || '/' in decoded) return null
            decodedSegments.add(decoded)
        }
        val cleanSegments = validateSegments(decodedSegments) ?: return null
        return Parsed(
            shareName = cleanShare,
            relativePath = cleanSegments.joinToString("\\"),
        )
    }

    fun parse(uri: Uri?): Parsed? = parse(uri?.toString())

    private fun sanitizeShare(raw: String): String? {
        if (raw.any { it.code < 0x20 || it == '\u007F' }) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 80) return null
        if (trimmed == "." || trimmed == ".." || ".." in trimmed) return null
        if ('/' in trimmed || '\\' in trimmed) return null
        if (DRIVE_LETTER_PREFIX.matches(trimmed) || FORBIDDEN_CHARS.containsMatchIn(trimmed)) return null
        return SmbRecordingStorage.sanitizeShareName(trimmed)
    }

    private fun sanitizeRelativeSegments(raw: String): List<String>? {
        if (raw.isEmpty() || raw.any { it.code < 0x20 || it == '\u007F' }) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || DRIVE_LETTER_PREFIX.matches(trimmed)) return null
        val parts = trimmed.split('/', '\\').filter { it.isNotEmpty() }
        return validateSegments(parts)
    }

    private fun validateSegments(parts: List<String>): List<String>? {
        if (parts.isEmpty()) return null
        val clean = ArrayList<String>(parts.size)
        for (rawPart in parts) {
            if (rawPart.any { it.code < 0x20 || it == '\u007F' }) return null
            val part = rawPart.trim()
            if (part.isEmpty()) return null
            if (part == "." || part == ".." || ".." in part) return null
            if (DRIVE_LETTER_PREFIX.matches(part)) return null
            if (part.length > 255 || FORBIDDEN_CHARS.containsMatchIn(part)) return null
            clean.add(part)
        }
        return clean
    }

    private fun isUnreservedSegmentChar(ch: Char): Boolean =
        ch in 'A'..'Z' ||
            ch in 'a'..'z' ||
            ch in '0'..'9' ||
            ch == '-' || ch == '.' || ch == '_' || ch == '~' ||
            ch == '!' || ch == '$' || ch == '&' || ch == '\'' ||
            ch == '(' || ch == ')' || ch == '*' || ch == '+' ||
            ch == ',' || ch == ';' || ch == '=' || ch == '@'

    private fun encodeRfc3986Segment(segment: String): String {
        val bytes = segment.encodeToByteArray()
        return buildString(bytes.size) {
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                if (c < 0x80 && isUnreservedSegmentChar(c.toChar())) {
                    append(c.toChar())
                } else {
                    append('%')
                    append(HEX_UPPER[c ushr 4])
                    append(HEX_UPPER[c and 0x0F])
                }
            }
        }
    }

    private fun decodePercentUtf8(raw: String): String? {
        if ('%' !in raw) return raw
        val out = ArrayList<Byte>(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%') {
                if (i + 2 >= raw.length) return null
                val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                out.add(((hi shl 4) or lo).toByte())
                i += 3
            } else {
                val utf8 = ch.toString().encodeToByteArray()
                for (b in utf8) out.add(b)
                i++
            }
        }
        return runCatching { out.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
    }
}

/**
 * Sequential 1 MiB read-ahead buffer with seek-aware window reuse so high-bitrate (100+ Mbps)
 * 4K Blu-ray remuxes over LAN SMB2/SMB3 avoid per-read round-trip stalls.
 */
class SmbReadAheadBuffer(
    val capacityBytes: Int = DEFAULT_READ_AHEAD_BYTES,
) {
    init {
        require(capacityBytes > 0) { "capacityBytes must be positive" }
    }

    private val buffer = ByteArray(capacityBytes)

    var bufferStartOffset: Long = -1L
        private set

    var bufferValidLength: Int = 0
        private set

    val bufferEndOffset: Long
        get() = if (bufferValidLength > 0 && bufferStartOffset >= 0L) {
            bufferStartOffset + bufferValidLength.toLong()
        } else {
            -1L
        }

    fun reset() {
        bufferStartOffset = -1L
        bufferValidLength = 0
    }

    /** Returns how many contiguous buffered bytes are immediately readable at [fileOffset]. */
    fun availableAt(fileOffset: Long): Int {
        if (bufferValidLength <= 0 || bufferStartOffset < 0L) return 0
        if (fileOffset < bufferStartOffset) return 0
        val delta = fileOffset - bufferStartOffset
        if (delta >= bufferValidLength.toLong()) return 0
        return bufferValidLength - delta.toInt()
    }

    /**
     * Reads up to [length] bytes at [fileOffset] into [dst] starting at [dstOffset].
     * Serves directly from the buffered 1 MiB window on sequential hits or intra-window seeks;
     * on miss, refills up to [capacityBytes] (or until EOF) via [sourceReader].
     * Returns bytes read (`> 0`), `0` if `length == 0`, or `-1` on EOF.
     */
    fun read(
        fileOffset: Long,
        dst: ByteArray,
        dstOffset: Int,
        length: Int,
        refillToCapacity: Boolean = true,
        sourceReader: (offset: Long, target: ByteArray, targetOffset: Int, maxLen: Int) -> Int,
    ): Int {
        if (length <= 0) return 0
        val cached = availableAt(fileOffset)
        if (cached > 0) {
            val relPos = (fileOffset - bufferStartOffset).toInt()
            val toCopy = minOf(length, cached)
            System.arraycopy(buffer, relPos, dst, dstOffset, toCopy)
            return toCopy
        }

        reset()
        var filled = 0
        var readPos = fileOffset
        while (filled < capacityBytes) {
            val n = sourceReader(readPos, buffer, filled, capacityBytes - filled)
            if (n <= 0) break
            filled += n
            readPos += n.toLong()
            if (!refillToCapacity && filled >= minOf(length, capacityBytes)) {
                break
            }
        }

        if (filled <= 0) {
            reset()
            return -1
        }

        bufferStartOffset = fileOffset
        bufferValidLength = filled
        val toCopy = minOf(length, filled)
        System.arraycopy(buffer, 0, dst, dstOffset, toCopy)
        return toCopy
    }

    companion object {
        const val DEFAULT_READ_AHEAD_BYTES: Int = 1024 * 1024 // 1 MiB
    }
}

/**
 * Lightweight read-only SMB session handle used by [PlexSmbMedia3DataSource], [PlexSmbProber],
 * and [SmbLoopbackHttpProxy] so SMB transport can be bounded and unit-tested cleanly.
 */
interface SmbReadSession : Closeable {
    val fileLength: Long
    fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int
}

internal fun openDefaultSmbReadSession(config: SmbDvrConfig, relativePath: String): SmbReadSession {
    val handle = SmbRecordingStorage.openReadSession(config, relativePath)
    return object : SmbReadSession {
        override val fileLength: Long
            get() = handle.fileLength

        override fun readAt(offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int =
            try {
                handle.file.read(dst, offset, dstOffset, length)
            } catch (e: SMBApiException) {
                if (e.status == NtStatus.STATUS_END_OF_FILE) 0 else throw IOException("Plex SMB read error", e)
            }

        override fun close() = handle.close()
    }
}

sealed class PlexSmbProbeResult {
    data class Reachable(
        val fileLengthBytes: Long,
        val verifiedBytes: Int = 0,
    ) : PlexSmbProbeResult()

    data class Unreachable(
        val reason: String,
        val errorCode: String = "UNREACHABLE",
        val cause: Throwable? = null,
    ) : PlexSmbProbeResult()
}

/**
 * Off-main-thread bounded SMB share/file prober with strict connect/read timeouts.
 */
object PlexSmbProber {
    const val DEFAULT_PROBE_TIMEOUT_MS: Long = 2_500L
    const val MIN_PROBE_TIMEOUT_MS: Long = 250L
    const val MAX_PROBE_TIMEOUT_MS: Long = 10_000L
    private const val MAX_CONCURRENT_PROBES: Int = 4
    private const val MAX_QUEUED_PROBES: Int = 8

    private val probeThreadCounter = AtomicInteger(1)
    private val probeExecutor: ExecutorService by lazy {
        ThreadPoolExecutor(
            MAX_CONCURRENT_PROBES,
            MAX_CONCURRENT_PROBES,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(MAX_QUEUED_PROBES),
            { runnable ->
                Thread(runnable, "dialbird-smb-probe-${probeThreadCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        ).apply {
            allowCoreThreadTimeOut(true)
        }
    }

    suspend fun probeOffMain(
        uriString: String,
        plexConfigProvider: () -> PlexConfig?,
        fallbackSmbDvrConfigProvider: () -> SmbDvrConfig? = { null },
        timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
        verifyReadByte: Boolean = true,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
    ): PlexSmbProbeResult {
        val boundedTimeoutMs = timeoutMs.coerceIn(MIN_PROBE_TIMEOUT_MS, MAX_PROBE_TIMEOUT_MS)
        return withContext(ioDispatcher) {
            if (isRunningOnAndroidMainThread()) {
                return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "SMB probe must not run on the main thread",
                    errorCode = "MAIN_THREAD_BLOCKED",
                )
            }
            val parsed = PlexSmbUri.parseAnySmbUri(uriString)
                ?: return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "Invalid SMB URI",
                    errorCode = "INVALID_URI",
                )
            val targetCfg = if (parsed.isDvrAuthority) {
                fallbackSmbDvrConfigProvider()?.takeIf { it.isConfigured }
            } else {
                PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
                    shareName = parsed.shareName,
                    plexConfig = plexConfigProvider(),
                    fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider(),
                    uriHostOverride = parsed.hostOverride,
                )
            } ?: return@withContext PlexSmbProbeResult.Unreachable(
                reason = "Plex SMB credentials or LAN host not configured",
                errorCode = "NOT_CONFIGURED",
            )

            val sessionRef = AtomicReference<SmbReadSession?>(null)
            val timedOutOrCancelled = AtomicBoolean(false)
            val future = CompletableFuture<PlexSmbProbeResult>()

            try {
                probeExecutor.execute {
                    if (timedOutOrCancelled.get()) {
                        future.complete(PlexSmbProbeResult.Unreachable("SMB probe cancelled", "CANCELLED"))
                        return@execute
                    }
                    var session: SmbReadSession? = null
                    try {
                        session = sessionOpener(targetCfg, parsed.relativePath)
                        sessionRef.set(session)
                        if (timedOutOrCancelled.get()) {
                            runCatching { session.close() }
                            future.complete(PlexSmbProbeResult.Unreachable("SMB probe timed out", "TIMED_OUT"))
                            return@execute
                        }
                        val len = session.fileLength
                        var verified = 0
                        if (verifyReadByte && len != 0L) {
                            val oneByte = ByteArray(1)
                            val n = session.readAt(0L, oneByte, 0, 1)
                            if (n < 0) {
                                future.complete(PlexSmbProbeResult.Unreachable("SMB file unreadable", "UNREADABLE"))
                                return@execute
                            }
                            verified = n
                        }
                        future.complete(PlexSmbProbeResult.Reachable(fileLengthBytes = len, verifiedBytes = verified))
                    } catch (t: Throwable) {
                        future.complete(
                            PlexSmbProbeResult.Unreachable(
                                reason = t.message ?: "SMB probe failed",
                                errorCode = if (t is SecurityException) "AUTH_FAILED" else "IO_ERROR",
                                cause = t,
                            ),
                        )
                    } finally {
                        runCatching { session?.close() }
                        sessionRef.set(null)
                    }
                }
            } catch (_: RejectedExecutionException) {
                return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "Too many concurrent SMB probes",
                    errorCode = "PROBE_BUSY",
                )
            }

            val result = withTimeoutOrNull(boundedTimeoutMs) {
                suspendCancellableCoroutine<PlexSmbProbeResult> { cont ->
                    cont.invokeOnCancellation {
                        timedOutOrCancelled.set(true)
                        runCatching { sessionRef.getAndSet(null)?.close() }
                        future.cancel(true)
                    }
                    future.whenComplete { res, err ->
                        if (cont.isActive) {
                            if (res != null) {
                                cont.resumeWith(Result.success(res))
                            } else {
                                cont.resumeWith(
                                    Result.success(
                                        PlexSmbProbeResult.Unreachable(
                                            reason = err?.message ?: "SMB probe failed",
                                            errorCode = "IO_ERROR",
                                            cause = err,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            if (result == null) {
                timedOutOrCancelled.set(true)
                runCatching { sessionRef.getAndSet(null)?.close() }
                future.cancel(true)
                return@withContext PlexSmbProbeResult.Unreachable(
                    reason = "SMB probe timed out after ${boundedTimeoutMs}ms",
                    errorCode = "TIMED_OUT",
                )
            }
            result
        }
    }
}

/**
 * Generalized read-only LAN SMB2/SMB3 Media3 [DataSource] for `plexsmb://shareName/relative/path`
 * (and `smb://host/shareName/relative/path`) targets with a 1 MiB sequential read-ahead buffer
 * ([SmbReadAheadBuffer]) for smooth 100+ Mbps 4K remux streaming.
 */
@UnstableApi
class PlexSmbMedia3DataSource(
    private val plexConfigProvider: () -> PlexConfig?,
    private val fallbackSmbDvrConfigProvider: () -> SmbDvrConfig? = { null },
    readAheadBytes: Int = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES,
    private val sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
) : BaseDataSource(/* isNetwork = */ true) {

    private val readAhead = SmbReadAheadBuffer(readAheadBytes)
    private var currentUri: Uri? = null
    private var readSession: SmbReadSession? = null
    private var currentOffset: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        if (isRunningOnAndroidMainThread()) {
            throw IOException("SMB I/O must not run on the main thread")
        }
        transferInitializing(dataSpec)
        closedFlag = false
        currentUri = dataSpec.uri
        val parsed = PlexSmbUri.parseAnySmbUri(dataSpec.uri.toString())
            ?: throw IOException("Invalid Plex SMB URI")
        val targetCfg = if (parsed.isDvrAuthority) {
            fallbackSmbDvrConfigProvider()?.takeIf { it.isConfigured }
        } else {
            resolveReadOnlySmbConfig(
                shareName = parsed.shareName,
                plexConfig = plexConfigProvider(),
                fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider(),
                uriHostOverride = parsed.hostOverride,
            )
        } ?: throw IOException("Plex SMB credentials or LAN host not configured")

        val session = sessionOpener(targetCfg, parsed.relativePath)
        val fileLen = session.fileLength
        if (dataSpec.position < 0L || (fileLen >= 0L && dataSpec.position > fileLen)) {
            runCatching { session.close() }
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        readSession = session
        readAhead.reset()
        currentOffset = dataSpec.position
        bytesRemaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() && fileLen >= 0L ->
                minOf(dataSpec.length, (fileLen - currentOffset).coerceAtLeast(0L))
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            fileLen >= 0L -> (fileLen - currentOffset).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val session = readSession ?: throw IOException("Plex SMB data source is not open")
        val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }
        val bytesRead = readAhead.read(
            fileOffset = currentOffset,
            dst = buffer,
            dstOffset = offset,
            length = toRead,
            refillToCapacity = true,
        ) { smbOff, targetBuf, targetOff, maxLen ->
            if (closedFlag) {
                0
            } else {
                try {
                    session.readAt(smbOff, targetBuf, targetOff, maxLen)
                } catch (e: SMBApiException) {
                    if (e.status == NtStatus.STATUS_END_OF_FILE) {
                        0
                    } else {
                        throw IOException("Plex SMB read error", e)
                    }
                } catch (e: Exception) {
                    if (closedFlag) {
                        0
                    } else if (e is IOException) {
                        throw e
                    } else {
                        throw IOException("Plex SMB read error", e)
                    }
                }
            }
        }
        if (bytesRead <= 0) return C.RESULT_END_OF_INPUT
        currentOffset += bytesRead.toLong()
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining = (bytesRemaining - bytesRead.toLong()).coerceAtLeast(0L)
        }
        bytesTransferred(bytesRead)
        return bytesRead
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        closedFlag = true
        currentUri = null
        readAhead.reset()
        val session = readSession
        readSession = null
        runCatching { session?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        /**
         * Resolves a read-only [SmbDvrConfig] for opening a `plexsmb://shareName/...` or
         * `smb://host/shareName/...` target, preferring [PlexConfig] SMB settings and falling
         * back to [SmbDvrConfig] host/credentials.
         */
        @JvmOverloads
        fun resolveReadOnlySmbConfig(
            shareName: String,
            plexConfig: PlexConfig?,
            fallbackSmbDvrConfig: SmbDvrConfig? = null,
            uriHostOverride: String? = null,
        ): SmbDvrConfig? {
            val cleanShare = SmbRecordingStorage.sanitizeShareName(shareName) ?: return null
            val cleanUriHost = uriHostOverride?.trim().orEmpty()
            val authorizedPlexHosts = buildSet {
                plexConfig?.smbHostOverride?.trim()
                    ?.takeIf { it.isNotEmpty() && LanHostAddressPolicy.isAllowedLanHostString(it) }
                    ?.let { add(it.lowercase()) }
                for (rawUrl in plexConfig?.lanBaseUrls.orEmpty() + plexConfig?.tailscaleBaseUrls.orEmpty()) {
                    val parsedHost = rawUrl.trim().toParsedHttpUrlOrNull()?.host.orEmpty()
                    if (parsedHost.isEmpty()) continue
                    val plexDirectIp = LanHostAddressPolicy.parsePlexDirectIpBytes(parsedHost)
                    val candidate = if (plexDirectIp != null && plexDirectIp.size == 4) {
                        plexDirectIp.joinToString(".") { (it.toInt() and 0xFF).toString() }
                    } else {
                        parsedHost
                    }
                    if (LanHostAddressPolicy.isAllowedLanHostString(candidate)) {
                        add(candidate.lowercase())
                    }
                }
            }
            val fallbackHost = fallbackSmbDvrConfig?.host?.trim().orEmpty().takeIf {
                it.isNotEmpty() && LanHostAddressPolicy.isAllowedLanHostString(it)
            }.orEmpty()
            val usePlexTarget: Boolean
            val effectiveHost: String
            if (cleanUriHost.isNotEmpty()) {
                if (!LanHostAddressPolicy.isAllowedLanHostString(cleanUriHost)) return null
                when {
                    cleanUriHost.lowercase() in authorizedPlexHosts -> {
                        usePlexTarget = true
                        effectiveHost = cleanUriHost
                    }
                    fallbackHost.isNotEmpty() && cleanUriHost.equals(fallbackHost, ignoreCase = true) -> {
                        usePlexTarget = false
                        effectiveHost = cleanUriHost
                    }
                    else -> return null
                }
            } else {
                val defaultPlexHost = plexConfig?.smbHostOverride?.trim()
                    ?.takeIf { it.isNotEmpty() && LanHostAddressPolicy.isAllowedLanHostString(it) }
                    ?: authorizedPlexHosts.firstOrNull().orEmpty()
                if (defaultPlexHost.isNotEmpty()) {
                    usePlexTarget = true
                    effectiveHost = defaultPlexHost
                } else {
                    usePlexTarget = false
                    effectiveHost = fallbackHost
                }
            }
            if (effectiveHost.isBlank()) return null

            // Never send DVR fallback SMB credentials to Plex-derived hosts, and never OR
            // unencrypted SMB2 fallback across distinct Plex and DVR configurations.
            val username = if (usePlexTarget) plexConfig?.smbUsername.orEmpty() else fallbackSmbDvrConfig?.username.orEmpty()
            val password = if (usePlexTarget) plexConfig?.smbPassword.orEmpty() else fallbackSmbDvrConfig?.password.orEmpty()
            val domain = if (usePlexTarget) plexConfig?.smbDomain.orEmpty() else fallbackSmbDvrConfig?.domain.orEmpty()
            val allowSmb2Fallback = if (usePlexTarget) {
                plexConfig?.smbAllowUnencryptedSmb2Fallback == true
            } else {
                fallbackSmbDvrConfig?.allowUnencryptedSmb2Fallback == true
            }

            return SmbDvrConfig(
                enabled = true,
                host = effectiveHost,
                share = cleanShare,
                subdir = "",
                username = username,
                password = password,
                domain = domain,
                allowUnencryptedSmb2Fallback = allowSmb2Fallback,
            )
        }
    }
}

@UnstableApi
class PlexSmbDataSourceFactory(
    private val plexConfigProvider: () -> PlexConfig?,
    private val fallbackSmbDvrConfigProvider: () -> SmbDvrConfig? = { null },
    private val transferListener: TransferListener? = null,
    private val readAheadBytes: Int = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES,
    private val sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = PlexSmbMedia3DataSource(
        plexConfigProvider = plexConfigProvider,
        fallbackSmbDvrConfigProvider = fallbackSmbDvrConfigProvider,
        readAheadBytes = readAheadBytes,
        sessionOpener = sessionOpener,
    ).apply {
        transferListener?.let(::addTransferListener)
    }
}

/**
 * Bounded loopback-only (`127.0.0.1`) HTTP/1.1 Range-streaming proxy serving `plexsmb://` and `smb://`
 * files chunk-by-chunk for `libmpv` or HTTP-only consumers with bounded in-flight buffering and
 * concurrent stream backpressure.
 */
class SmbLoopbackHttpProxy(
    private val readAheadBytes: Int = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES,
    private val writeChunkBytes: Int = DEFAULT_WRITE_CHUNK_BYTES,
    private val maxConcurrentStreams: Int = DEFAULT_MAX_CONCURRENT_STREAMS,
    private val maxRegisteredRoutes: Int = DEFAULT_MAX_REGISTERED_ROUTES,
    private val sessionOpener: (SmbDvrConfig, String) -> SmbReadSession = ::openDefaultSmbReadSession,
) : Closeable {

    init {
        require(readAheadBytes > 0) { "readAheadBytes must be positive" }
        require(writeChunkBytes > 0) { "writeChunkBytes must be positive" }
        require(maxConcurrentStreams > 0) { "maxConcurrentStreams must be positive" }
        require(maxRegisteredRoutes > 0) { "maxRegisteredRoutes must be positive" }
    }

    data class ByteRangeSpec(
        val start: Long,
        val endInclusive: Long,
    )

    private data class RouteEntry(
        val config: SmbDvrConfig,
        val relativePath: String,
    )

    private val lock = Any()
    private val proxyToken: String = randomHexToken(24)
    private val routes = LinkedHashMap<String, RouteEntry>()
    private val closed = AtomicBoolean(false)
    private val streamPermits = Semaphore(maxConcurrentStreams)
    private val workerCounter = AtomicInteger(1)
    private val workerExecutor: ExecutorService = ThreadPoolExecutor(
        maxConcurrentStreams * 2,
        maxConcurrentStreams * 2 + 4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        { r ->
            Thread(r, "dialbird-smb-proxy-worker-${workerCounter.getAndIncrement()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = 0

    @Volatile
    private var acceptThread: Thread? = null

    fun activeRouteCount(): Int = synchronized(lock) { routes.size }

    fun portOrZero(): Int = boundPort

    suspend fun registerAnySmbUriOffMain(
        smbUri: String,
        plexConfigProvider: () -> PlexConfig?,
        fallbackSmbDvrConfigProvider: () -> SmbDvrConfig? = { null },
        timeoutMs: Long = PlexSmbProber.DEFAULT_PROBE_TIMEOUT_MS,
    ): String? {
        val probe = PlexSmbProber.probeOffMain(
            uriString = smbUri,
            plexConfigProvider = plexConfigProvider,
            fallbackSmbDvrConfigProvider = fallbackSmbDvrConfigProvider,
            timeoutMs = timeoutMs,
        )
        if (probe !is PlexSmbProbeResult.Reachable) return null
        val parsed = PlexSmbUri.parseAnySmbUri(smbUri) ?: return null
        val cfg = withContext(Dispatchers.IO) {
            if (parsed.isDvrAuthority) {
                fallbackSmbDvrConfigProvider()?.takeIf { it.isConfigured }
            } else {
                PlexSmbMedia3DataSource.resolveReadOnlySmbConfig(
                    shareName = parsed.shareName,
                    plexConfig = plexConfigProvider(),
                    fallbackSmbDvrConfig = fallbackSmbDvrConfigProvider(),
                    uriHostOverride = parsed.hostOverride,
                )
            }
        } ?: return null
        return registerTarget(cfg, parsed.relativePath)
    }

    fun registerTarget(config: SmbDvrConfig, relativePath: String): String? {
        if (closed.get()) return null
        val cleanRel = SmbRecordingStorage.sanitizeRelativeFilePath(relativePath) ?: return null
        val port = ensureStarted() ?: return null
        val routeId = randomHexToken(16)
        val routeKey = "$proxyToken/$routeId"
        synchronized(lock) {
            if (closed.get()) return null
            while (routes.size >= maxRegisteredRoutes) {
                val eldestKey = routes.keys.firstOrNull() ?: break
                routes.remove(eldestKey)
            }
            routes[routeKey] = RouteEntry(config = config, relativePath = cleanRel)
        }
        val ext = cleanRel.substringAfterLast('.', "").lowercase(Locale.US)
        val safeExt = if (ext.isEmpty() || ext.length > 8 || ext.any { !it.isLetterOrDigit() }) "mkv" else ext
        return "http://127.0.0.1:$port/$routeKey/stream.$safeExt"
    }

    fun revokeUrl(urlString: String?) {
        val raw = urlString?.trim().orEmpty()
        if (raw.isEmpty()) return
        val afterHost = raw.substringAfter("://", "")
            .substringAfter('/', "")
            .substringBefore('?')
            .substringBefore('#')
        val segs = afterHost.split('/').filter { it.isNotEmpty() }
        if (segs.size < 2) return
        val key = "${segs[0]}/${segs[1]}"
        synchronized(lock) {
            routes.remove(key)
        }
    }

    private fun ensureStarted(): Int? {
        val existing = boundPort
        if (existing > 0 && serverSocket?.isClosed == false) return existing
        synchronized(lock) {
            if (closed.get()) return null
            if (boundPort > 0 && serverSocket?.isClosed == false) return boundPort
            val ss = runCatching {
                ServerSocket(0, 16, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
            }.getOrNull() ?: return null
            serverSocket = ss
            boundPort = ss.localPort
            val t = Thread({ acceptLoop(ss) }, "dialbird-smb-proxy-accept").apply { isDaemon = true }
            acceptThread = t
            t.start()
            return boundPort
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: IOException) {
                break
            }
            if (closed.get()) {
                runCatching { client.close() }
                break
            }
            try {
                workerExecutor.execute {
                    handleClient(client)
                }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val headerBytes = ByteArray(MAX_HTTP_HEADER_BYTES)
            var headerLen = 0
            while (headerLen < headerBytes.size) {
                val b = input.read()
                if (b < 0) break
                headerBytes[headerLen++] = b.toByte()
                if (headerLen >= 4 &&
                    headerBytes[headerLen - 4] == '\r'.code.toByte() &&
                    headerBytes[headerLen - 3] == '\n'.code.toByte() &&
                    headerBytes[headerLen - 2] == '\r'.code.toByte() &&
                    headerBytes[headerLen - 1] == '\n'.code.toByte()
                ) {
                    break
                }
            }
            if (headerLen <= 0) return
            val rawHeader = String(headerBytes, 0, headerLen, Charsets.UTF_8)
            val lines = rawHeader.split("\r\n")
            val requestLineParts = lines.firstOrNull()?.split(' ').orEmpty()
            if (requestLineParts.size < 2) return
            val method = requestLineParts[0].uppercase(Locale.US)
            val reqPath = requestLineParts[1].substringBefore('?').trim('/')
            val segs = reqPath.split('/').filter { it.isNotEmpty() }
            val routeKey = if (segs.size >= 2) "${segs[0]}/${segs[1]}" else ""
            val entry = synchronized(lock) { routes[routeKey] }
            val out = socket.getOutputStream()

            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            if (method != "GET" && method != "HEAD") {
                out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            if (!runCatching { streamPermits.tryAcquire(2_000L, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                out.write(
                    "HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                out.flush()
                return
            }

            try {
                val rangeHeader = lines.firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                    ?.substringAfter(':', "")
                    ?.trim()
                val session = try {
                    sessionOpener(entry.config, entry.relativePath)
                } catch (_: Throwable) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                session.use { activeSession ->
                    val fileSize = activeSession.fileLength.coerceAtLeast(0L)
                    var startOffset = 0L
                    var endInclusive = if (fileSize > 0L) fileSize - 1L else -1L
                    var isPartial = false
                    if (!rangeHeader.isNullOrBlank()) {
                        val parsedRange = parseByteRange(rangeHeader, fileSize)
                        if (parsedRange == null || (fileSize > 0L && parsedRange.start >= fileSize)) {
                            out.write(
                                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$fileSize\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            out.flush()
                            return
                        }
                        startOffset = parsedRange.start
                        endInclusive = parsedRange.endInclusive
                        isPartial = true
                    }

                    val contentLength = if (fileSize == 0L || endInclusive < startOffset) {
                        0L
                    } else {
                        endInclusive - startOffset + 1L
                    }
                    val contentType = contentTypeForPath(entry.relativePath)
                    val hdr = buildString {
                        append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                        append("Content-Type: ").append(contentType).append("\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Content-Length: ").append(contentLength).append("\r\n")
                        if (isPartial && fileSize > 0L) {
                            append("Content-Range: bytes ").append(startOffset).append('-').append(endInclusive)
                                .append('/').append(fileSize).append("\r\n")
                        }
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    out.flush()

                    if (method == "HEAD" || contentLength <= 0L) return

                    val readAhead = SmbReadAheadBuffer(readAheadBytes)
                    val chunkBuf = ByteArray(minOf(writeChunkBytes.toLong(), contentLength).toInt().coerceAtLeast(1))
                    var pos = startOffset
                    var remaining = contentLength
                    while (remaining > 0L && !closed.get()) {
                        val toRead = minOf(chunkBuf.size.toLong(), remaining).toInt()
                        val n = readAhead.read(
                            fileOffset = pos,
                            dst = chunkBuf,
                            dstOffset = 0,
                            length = toRead,
                            refillToCapacity = true,
                        ) { smbOff, dstBuf, dstOff, maxLen ->
                            activeSession.readAt(smbOff, dstBuf, dstOff, maxLen)
                        }
                        if (n <= 0) break
                        out.write(chunkBuf, 0, n)
                        pos += n.toLong()
                        remaining -= n.toLong()
                    }
                    out.flush()
                }
            } finally {
                streamPermits.release()
            }
        } catch (_: Throwable) {
            // Client disconnected or socket closed mid-stream.
        } finally {
            runCatching { socket.close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(lock) {
            routes.clear()
            boundPort = 0
            runCatching { serverSocket?.close() }
            serverSocket = null
        }
        runCatching { workerExecutor.shutdownNow() }
    }

    companion object {
        const val DEFAULT_WRITE_CHUNK_BYTES: Int = 256 * 1024
        const val DEFAULT_MAX_CONCURRENT_STREAMS: Int = 4
        const val DEFAULT_MAX_REGISTERED_ROUTES: Int = 16
        private const val MAX_HTTP_HEADER_BYTES: Int = 16 * 1024
        private val RNG = SecureRandom()
        private val HEX = "0123456789abcdef".toCharArray()

        fun parseByteRange(header: String, fileSize: Long): ByteRangeSpec? {
            if (fileSize <= 0L) return null
            val lower = header.lowercase(Locale.US).trim()
            if (!lower.startsWith("bytes=")) return null
            val spec = lower.removePrefix("bytes=").substringBefore(',').trim()
            val dashIdx = spec.indexOf('-')
            if (dashIdx < 0) return null
            val left = spec.substring(0, dashIdx).trim()
            val right = spec.substring(dashIdx + 1).trim()
            if (left.isEmpty()) {
                val suffix = right.toLongOrNull() ?: return null
                if (suffix <= 0L || fileSize <= 0L) return null
                val start = (fileSize - suffix).coerceAtLeast(0L)
                return ByteRangeSpec(start = start, endInclusive = fileSize - 1L)
            }
            val start = left.toLongOrNull() ?: return null
            if (start < 0L) return null
            if (right.isEmpty()) {
                if (fileSize > 0L && start >= fileSize) return null
                val end = if (fileSize > 0L) fileSize - 1L else start
                return ByteRangeSpec(start = start, endInclusive = end)
            }
            val reqEnd = right.toLongOrNull() ?: return null
            if (reqEnd < start) return null
            if (fileSize > 0L && start >= fileSize) return null
            val clampedEnd = if (fileSize > 0L) minOf(reqEnd, fileSize - 1L) else reqEnd
            return ByteRangeSpec(start = start, endInclusive = clampedEnd)
        }

        internal fun contentTypeForPath(path: String): String = when (path.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            else -> "video/mp2t"
        }

        private fun randomHexToken(byteLen: Int): String {
            val bytes = ByteArray(byteLen)
            RNG.nextBytes(bytes)
            return buildString(byteLen * 2) {
                for (b in bytes) {
                    val v = b.toInt() and 0xFF
                    append(HEX[v ushr 4])
                    append(HEX[v and 0x0F])
                }
            }
        }
    }
}
