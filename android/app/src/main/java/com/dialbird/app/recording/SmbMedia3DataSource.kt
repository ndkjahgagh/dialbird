package com.dialbird.app.recording

import android.content.Context
import android.net.Uri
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
import com.dialbird.app.data.smb.SmbSessionPool
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale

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
    readAheadBytes: Int = SmbReadAheadBuffer.DEFAULT_READ_AHEAD_BYTES,
    private val sessionOpener: ((SmbDvrConfig, String) -> SmbReadSession)? = null,
    private val sessionPool: SmbSessionPool? = null,
) : BaseDataSource(/* isNetwork = */ true) {

    constructor(config: SmbDvrConfig, relativePath: String) : this({ config }, relativePath)

    private val readAhead = SmbReadAheadBuffer(readAheadBytes)
    private var currentUri: Uri? = null
    private var readHandle: SmbRecordingStorageBase.ReadHandle? = null
    private var customSession: SmbReadSession? = null
    private var activeLease: SmbSessionPool.Lease? = null
    private var currentOffset: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        readAhead.reset()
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
        val fileLen = if (sessionOpener != null) {
            val session = sessionOpener.invoke(cfg, targetPath)
            val len = session.fileLength
            if (dataSpec.position < 0L || (len >= 0L && dataSpec.position > len)) {
                session.close()
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            customSession = session
            len
        } else if (sessionPool != null) {
            // P57: Reuse pooled SMB2/SMB3 read sessions across Media3 seeks instead of
            // re-running full TCP/SMB handshake on every seek.
            val routeKey = "${SmbRecordingStorage.computeTargetId(cfg).orEmpty()}|$targetPath"
            val lease = sessionPool.acquire(routeKey, cfg, targetPath)
            val len = if (lease.reused) {
                // A capture may have finished while this session was idle.
                try {
                    lease.session.refreshFileLength()
                } catch (failure: Throwable) {
                    lease.markBroken()
                    lease.close()
                    throw failure
                }
            } else {
                lease.session.fileLength
            }
            if (dataSpec.position < 0L || (len >= 0L && dataSpec.position > len)) {
                lease.close()
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            activeLease = lease
            customSession = lease.session
            len
        } else {
            val handle = SmbRecordingStorage.openReadSession(cfg, targetPath)
            val len = handle.fileLength
            if (dataSpec.position < 0L || (len >= 0L && dataSpec.position > len)) {
                handle.close()
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            readHandle = handle
            len
        }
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
        val handle = readHandle
        val custom = customSession
        if (handle == null && custom == null) throw IOException("SMB data source is not open")
        var stallWaitedMs = 0L
        while (!closedFlag) {
            val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                length
            } else {
                minOf(length.toLong(), bytesRemaining).toInt()
            }
            val maxFetch = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                readAhead.capacityBytes
            } else {
                minOf(bytesRemaining, readAhead.capacityBytes.toLong()).toInt().coerceAtLeast(1)
            }
            // P02: Serve sequential TS/MP4 reads through 1 MiB SmbReadAheadBuffer; for growing recordings,
            // accept short refills immediately without blocking for a full buffer fill.
            val bytesRead = readAhead.read(
                fileOffset = currentOffset,
                dst = buffer,
                dstOffset = offset,
                length = toRead,
                refillToCapacity = true,
                maxFetchBytes = maxFetch,
                allowShortFill = openedGrowing,
            ) { srcOffset, target, targetOffset, maxLen ->
                try {
                    val n = if (custom != null) {
                        custom.readAt(srcOffset, target, targetOffset, maxLen)
                    } else {
                        handle!!.file.read(target, srcOffset, targetOffset, maxLen)
                    }
                    if (n <= 0) -1 else n
                } catch (e: SMBApiException) {
                    if (e.status == NtStatus.STATUS_END_OF_FILE) {
                        -1
                    } else {
                        activeLease?.markBroken()
                        throw IOException("SMB read error", e)
                    }
                } catch (e: Exception) {
                    if (closedFlag) return@read -1
                    activeLease?.markBroken()
                    if (e is IOException) throw e
                    throw IOException("SMB read error", e)
                }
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
        readAhead.reset()
        currentUri = null
        val handle = readHandle
        readHandle = null
        runCatching { handle?.close() }
        val lease = activeLease
        activeLease = null
        val custom = customSession
        customSession = null
        if (lease != null) {
            runCatching { lease.close() }
        } else {
            runCatching { custom?.close() }
        }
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
    private val sessionPool: SmbSessionPool? = null,
) : DataSource.Factory {
    constructor(config: SmbDvrConfig, relativePath: String? = null) : this({ config }, relativePath)

    override fun createDataSource(): DataSource = SmbMedia3DataSource(
        configProvider = configProvider,
        relativePath = relativePath,
        expectedTargetId = expectedTargetId,
        isGrowingProvider = isGrowingProvider,
        sessionPool = sessionPool,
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
    private val handleOpener: (Uri?) -> SafReadableHandle = { uri -> openDefaultSafHandle(context, uri) },
) : BaseDataSource(/* isNetwork = */ false) {
    internal class SafReadableHandle(
        val fileLength: Long,
        val stream: FileInputStream,
        private val closeAction: () -> Unit,
    ) : java.io.Closeable {
        override fun close() {
            runCatching { stream.close() }
            runCatching { closeAction() }
        }
    }

    private var currentUri: Uri? = null
    private var activeHandle: SafReadableHandle? = null
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private var openedGrowing: Boolean = false
    private val waitLock = Object()
    @Volatile private var closedFlag: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        closedFlag = false
        val previous = activeHandle
        activeHandle = null
        runCatching { previous?.close() }
        currentUri = dataSpec.uri
        if (dataSpec.position < 0L) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        val handle = handleOpener(dataSpec.uri)
        val fileLen = handle.fileLength
        if (fileLen >= 0L && dataSpec.position > fileLen) {
            runCatching { handle.close() }
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        if (dataSpec.position > 0L) {
            try {
                handle.stream.channel.position(dataSpec.position)
            } catch (e: Exception) {
                runCatching { handle.close() }
                throw IOException("Unable to seek SAF recording descriptor", e)
            }
        }
        activeHandle = handle
        openedGrowing = isGrowingProvider() && dataSpec.length == C.LENGTH_UNSET.toLong()
        bytesRemaining = when {
            openedGrowing -> C.LENGTH_UNSET.toLong()
            dataSpec.length != C.LENGTH_UNSET.toLong() && fileLen >= 0L ->
                minOf(dataSpec.length, (fileLen - dataSpec.position).coerceAtLeast(0L))
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            fileLen >= 0L -> (fileLen - dataSpec.position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L || closedFlag) return C.RESULT_END_OF_INPUT
        val stream = activeHandle?.stream ?: throw IOException("SAF data source is not open")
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
            if (!openedGrowing || closedFlag || stallWaitedMs >= MAX_GROWING_STALL_MS) {
                return C.RESULT_END_OF_INPUT
            }
            if (!isGrowingProvider()) {
                // Capture transitioned out of ACTIVE: drain any final bytes flushed before the writer closed.
                val finalRead = stream.read(buffer, offset, toRead)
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
        val handle = activeHandle
        activeHandle = null
        runCatching { handle?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    companion object {
        private fun openDefaultSafHandle(context: Context, uri: Uri?): SafReadableHandle {
            val targetUri = uri ?: throw IOException("Missing SAF recording URI")
            val descriptor = context.contentResolver.openFileDescriptor(targetUri, "r")
                ?: throw IOException("Unable to open SAF recording descriptor")
            return try {
                val fis = FileInputStream(descriptor.fileDescriptor)
                // Prefer live fstat via FileChannel.size() over cached ParcelFileDescriptor.statSize.
                val liveSize = runCatching { fis.channel.size() }.getOrNull()?.takeIf { it >= 0L }
                    ?: descriptor.statSize.takeIf { it >= 0L }
                    ?: -1L
                SafReadableHandle(
                    fileLength = liveSize,
                    stream = fis,
                    closeAction = { descriptor.close() },
                )
            } catch (t: Throwable) {
                runCatching { descriptor.close() }
                throw t
            }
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
    private val isExternalPartGrowingProvider: () -> Boolean = isGrowingProvider,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = RoutingDataSource(
        appContext = context.applicationContext,
        defaultSource = DefaultDataSource.Factory(context.applicationContext).createDataSource(),
        smbSourceFactory = smbDataSourceFactory,
        isGrowingProvider = isGrowingProvider,
        isExternalPartGrowingProvider = isExternalPartGrowingProvider,
        httpSourceFactory = httpDataSourceFactory,
    )

    private class RoutingDataSource(
        private val appContext: Context,
        private val defaultSource: DataSource,
        private val smbSourceFactory: DataSource.Factory?,
        private val isGrowingProvider: () -> Boolean,
        private val isExternalPartGrowingProvider: () -> Boolean,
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
                isExternalPartGrowingProvider() && scheme.equals("content", ignoreCase = true) -> {
                    growingSafSource ?: GrowingSafDataSource(appContext, isExternalPartGrowingProvider).also { created ->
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
            val sessionRoot = if (isSessionDir) grandParent else parent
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
            if (part.all { it == '.' }) return null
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
    private val sessionPool: SmbSessionPool? = null,
) : BaseDataSource(/* isNetwork = */ true) {

    private val readAhead = SmbReadAheadBuffer(readAheadBytes)
    private var currentUri: Uri? = null
    private var readSession: SmbReadSession? = null
    private var activeLease: SmbSessionPool.Lease? = null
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

        val (session, fileLen) = if (sessionPool != null) {
            val routeKey = "${SmbRecordingStorage.computeTargetId(targetCfg).orEmpty()}|${parsed.relativePath}"
            val lease = sessionPool.acquire(routeKey, targetCfg, parsed.relativePath)
            val len = if (lease.reused) {
                try {
                    lease.session.refreshFileLength()
                } catch (failure: Throwable) {
                    lease.markBroken()
                    runCatching { lease.close() }
                    throw failure
                }
            } else {
                lease.session.fileLength
            }
            if (dataSpec.position < 0L || (len >= 0L && dataSpec.position > len)) {
                runCatching { lease.close() }
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            activeLease = lease
            lease.session to len
        } else {
            val openedSession = sessionOpener(targetCfg, parsed.relativePath)
            val len = openedSession.fileLength
            if (dataSpec.position < 0L || (len >= 0L && dataSpec.position > len)) {
                runCatching { openedSession.close() }
                throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            }
            openedSession to len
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
        val maxFetch = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            readAhead.capacityBytes
        } else {
            minOf(readAhead.capacityBytes.toLong(), bytesRemaining).toInt().coerceAtLeast(1)
        }
        val shouldRefill = bytesRemaining == C.LENGTH_UNSET.toLong() || bytesRemaining > toRead.toLong()
        val bytesRead = readAhead.read(
            fileOffset = currentOffset,
            dst = buffer,
            dstOffset = offset,
            length = toRead,
            refillToCapacity = shouldRefill,
            maxFetchBytes = maxFetch,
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
                        activeLease?.markBroken()
                        throw IOException("Plex SMB read error", e)
                    }
                } catch (e: Exception) {
                    if (closedFlag) {
                        0
                    } else {
                        activeLease?.markBroken()
                        if (e is IOException) {
                            throw e
                        } else {
                            throw IOException("Plex SMB read error", e)
                        }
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
        val lease = activeLease
        activeLease = null
        val session = readSession
        readSession = null
        if (lease != null) {
            runCatching { lease.close() }
        } else {
            runCatching { session?.close() }
        }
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
                    ?.let { add(it.lowercase(Locale.ROOT)) }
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
                        add(candidate.lowercase(Locale.ROOT))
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
                    cleanUriHost.lowercase(Locale.ROOT) in authorizedPlexHosts -> {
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
    private val sessionPool: SmbSessionPool? = null,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = PlexSmbMedia3DataSource(
        plexConfigProvider = plexConfigProvider,
        fallbackSmbDvrConfigProvider = fallbackSmbDvrConfigProvider,
        readAheadBytes = readAheadBytes,
        sessionOpener = sessionOpener,
        sessionPool = sessionPool,
    ).apply {
        transferListener?.let(::addTransferListener)
    }
}
