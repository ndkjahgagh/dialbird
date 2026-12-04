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
import com.dialbird.app.data.config.SmbDvrConfig
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile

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
            val stepStart = System.nanoTime()
            synchronized(waitLock) {
                if (!closedFlag && isGrowingProvider()) {
                    try {
                        waitLock.wait(GROWING_POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return C.RESULT_END_OF_INPUT
                    }
                }
            }
            val elapsedMs = ((System.nanoTime() - stepStart) / 1_000_000L).coerceAtLeast(GROWING_POLL_INTERVAL_MS)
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

    companion object {
        private const val GROWING_POLL_INTERVAL_MS = 250L
        // Tolerate long upstream provider stalls while capture remains ACTIVE; close() cancels immediately.
        private const val MAX_GROWING_STALL_MS = 10L * 60_000L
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
        val len = handle.length()
        if (dataSpec.position < 0L || dataSpec.position > len) {
            handle.close()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        handle.seek(dataSpec.position)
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
            val stepStart = System.nanoTime()
            synchronized(waitLock) {
                if (!closedFlag && isGrowingProvider()) {
                    try {
                        waitLock.wait(GROWING_POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return C.RESULT_END_OF_INPUT
                    }
                }
            }
            val elapsedMs = ((System.nanoTime() - stepStart) / 1_000_000L).coerceAtLeast(GROWING_POLL_INTERVAL_MS)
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

    companion object {
        private const val GROWING_POLL_INTERVAL_MS = 250L
        // Tolerate long upstream provider stalls while capture remains ACTIVE; close() cancels immediately.
        private const val MAX_GROWING_STALL_MS = 10L * 60_000L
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
            val stepStart = System.nanoTime()
            synchronized(waitLock) {
                if (!closedFlag && isGrowingProvider()) {
                    try {
                        waitLock.wait(GROWING_POLL_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return C.RESULT_END_OF_INPUT
                    }
                }
            }
            val elapsedMs = ((System.nanoTime() - stepStart) / 1_000_000L).coerceAtLeast(GROWING_POLL_INTERVAL_MS)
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

    companion object {
        private const val GROWING_POLL_INTERVAL_MS = 250L
        // Tolerate long upstream provider stalls while capture remains ACTIVE; close() cancels immediately.
        private const val MAX_GROWING_STALL_MS = 10L * 60_000L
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
                (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
                    httpSourceFactory != null -> {
                    httpSource ?: httpSourceFactory.createDataSource().also { created ->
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
            val isSessionDir = parent.name.startsWith("session-") && parent.parentFile != null
            val sessionRoot = if (isSessionDir) parent.parentFile!! else parent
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
