package com.dialbird.app.recording

import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.platformElapsedRealtimeMs
import com.dialbird.app.vod.HttpRangeTransferEngine
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.internal.http2.ConnectionShutdownException
import okhttp3.internal.http2.StreamResetException
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

enum class CaptureMessageKey {
    NO_HTTP,
    NO_MEDIA,
    FORMAT_CHANGED,
    UNSUPPORTED_STREAM,
    EXTERNAL_FALLBACK,
    PART_UNAVAILABLE,
    STORAGE_UNAVAILABLE,
    STREAM_PROTECTED,
    INVALID_HLS_LOCATION,
    INVALID_HLS_SEGMENT,
    FRAGMENTED_HLS_FALLBACK,
    INVALID_HLS_INIT,
    UNSUPPORTED_HLS,
    NO_HLS_VARIANT,
    MULTITRACK_HLS_FALLBACK,
    ENCRYPTED_HLS,
    INVALID_PLAYLIST_URL,
    EXPECTED_MEDIA_PLAYLIST,
    EMPTY_PLAYLIST,
    PLAYLIST_TOO_LARGE,
    LOW_STORAGE,
    HTTP_ERROR,
    BYTE_RANGE_ERROR,
    EMPTY_SEGMENT,
}

fun interface CaptureMessageResolver {
    fun resolve(key: CaptureMessageKey, fallback: String, vararg args: Any): String
}

class CaptureError(
    message: String,
    val detailCode: String? = null,
) : IOException(message)
private class TemporaryResponse(val code: Int) : IOException("Provider returned HTTP $code.")
private class PartialExternalSegmentException(message: String, cause: Throwable? = null) : IOException(message, cause)
private class CaptureStoppedException : IOException("Recording stopped")
internal fun matchesSegmentRange(request: String, contentRange: String?): Boolean {
    val value = contentRange?.trim() ?: return false
    if (!value.startsWith("bytes ", ignoreCase = true) || !request.startsWith("bytes=")) return false
    val interval = value.substringBefore('/').substring(6)
    if (interval != request.substring(6)) return false
    val start = interval.substringBefore('-').toLongOrNull() ?: return false
    val end = interval.substringAfter('-', "").toLongOrNull() ?: return false
    val size = value.substringAfter('/', "")
    return start >= 0 && end >= start && (size == "*" || (size.toLongOrNull() ?: return false) > end)
}

internal fun checkTransportPackets(chunk: ByteArray, count: Int, offset: Long) {
    var sync = ((188L - offset % 188L) % 188L).toInt()
    while (sync < count) {
        if (chunk[sync].toInt() != 0x47) throw IOException("Invalid transport stream packet")
        sync += 188
    }
}

private class DirectByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
    fun rawBuffer(): ByteArray = buf
    fun rawCount(): Int = count
}

/** One writer per recording. Files referenced by the offline playlists have already been fully written. */
class LiveCapture(
    private val dir: File,
    private val request: ResolvedPlaybackRequest,
    private val endMs: Long,
    private val client: OkHttpClient = IptvHttpClient.sharedBaseClient,
    private val outputStreamFactory: (() -> OutputStream?)? = null,
    private val onStorageFallback: ((String) -> Unit)? = null,
    private val onBytesWritten: ((Long) -> Unit)? = null,
    private val messageResolver: CaptureMessageResolver? = null,
    private val backupRequestProvider: (() -> ResolvedPlaybackRequest?)? = null,
    private val onBackupFailover: ((Int) -> Unit)? = null,
    private val onAdMarkersUpdated: ((List<AdBreakMarker>) -> Unit)? = null,
    /**
     * Once every backup feed is exhausted, keep reconnecting to the active feed (capped exponential backoff)
     * for up to this long without new media before giving up. `0` restores the old give-up-immediately behaviour.
     */
    private val reconnectOutageBudgetMs: Long = DEFAULT_RECONNECT_OUTAGE_BUDGET_MS,
    private val warnThresholdBytes: Long = RecordingDiskSpacePolicy.DEFAULT_WARN_THRESHOLD_BYTES,
    private val stopThresholdBytes: Long = RecordingDiskSpacePolicy.DEFAULT_STOP_THRESHOLD_BYTES,
    private val diskSpaceCheckIntervalMs: Long = RecordingDiskSpacePolicy.POLL_INTERVAL_MS,
    private val onDiskSpaceWarning: (() -> Unit)? = null,
) {
    private fun msg(key: CaptureMessageKey, fallback: String, vararg args: Any): String =
        messageResolver?.resolve(key, fallback, *args) ?: fallback

    private var activeRequest: ResolvedPlaybackRequest = request
    private var origin: HttpUrl = request.url.toHttpUrlOrNull()
        ?: throw CaptureError(msg(CaptureMessageKey.NO_HTTP, "The channel did not supply an HTTP stream."), RecordingDetailCodes.STREAM_ERROR)
    private val sessionRoot: File = if (dir.name.startsWith("session-") && dir.parentFile != null) dir.parentFile!! else dir
    private var activeDir: File = dir
    private var activeSessionMode: String = ""
    private var rotatedOnFailover = false
    private var nextSessionIndex: Int = maxOf(
        sessionRoot.listFiles().orEmpty().mapNotNull { f ->
            if (f.isDirectory && f.name.startsWith("session-")) f.name.removePrefix("session-").toIntOrNull() else null
        }.maxOrNull() ?: 0,
        if (dir.name.startsWith("session-")) dir.name.removePrefix("session-").toIntOrNull() ?: 0 else 0,
    ) + 1
    private val active = AtomicReference<Call?>()
    @Volatile private var stopped = false
    private var missedSegments = false
    private var failoverCount = 0
    private val buffer = ByteArray(STREAM_BUFFER_BYTES)
    private val scte35Scanner by lazy { Scte35TsScanner(elapsedRealtimeClock()) }
    private var lastReportedMarkers: List<AdBreakMarker> = emptyList()
    private val triedFeedUrls = HashSet<String>().apply { add(request.url) }
    private var feedCandidatesExhausted = false
    private val hlsChildRefreshRetries = mutableMapOf<String, Int>()

    internal var elapsedRealtimeClock: () -> Long = ::platformElapsedRealtimeMs
    internal var wallClock: () -> Long = System::currentTimeMillis
    internal var sleepFn: (Long) -> Unit = Thread::sleep
    private var safOutput: OutputStream? = null
    private var lastDiskCheckElapsedMs: Long = Long.MIN_VALUE
    private var diskWarningSent: Boolean = false
    private var safAttempted = false
    private var safDisabled = false
    private var fallbackNotified = false
    private var safSegmentBuffer: DirectByteArrayOutputStream? = null
    private var totalBytesWritten = 0L
    private var hasOutageStart = false
    private var outageStartedAtMs = 0L
    private var outageBytesMark = -1L
    /** Bytes captured when the feed last ended well before [endMs]; `-1` while that has not happened. */
    private var earlyEndBytesMark = -1L
    private var earlyEndReopens = 0

    private enum class HlsCaptureOutcome {
        ENDED,
        ENDED_EARLY,
        FAILED_OVER,
        FAILOVER_EXHAUSTED,
        ROTATE_PLAYLIST,
        REOPEN_ORIGIN,
        REFRESH_MASTER_AFTER_CHILD_FAILURE,
    }

    internal data class SegmentKey(
        val url: String,
        val byteRangeOffset: Long,
        val byteRangeLength: Long,
    )

    internal data class RotationResume(
        val lastKey: SegmentKey?,
        val nextSeq: Long,
    )

    private class PersistedTrackState {
        var count = 0
        var maxDuration = 1
        var lastDiscontinuity: Int? = null
        var lastMap: String? = null
        var lastCapturedKey: SegmentKey? = null
        var nextSequence: Long? = null
        /** Segment that keeps failing, how often it did, and how far capture has looked past it. */
        var failingSequence: Long? = null
        var failingAttempts = 0
        var probedUpToSequence = 0L
        /** Window end of the last playlist that ended before [nextSequence], and how often it advanced since. */
        var rollbackEnd: Long? = null
        var rollbackAdvances = 0
        val mapFiles = mutableMapOf<Triple<String, Long, Long>, String>()
        val lines = StringBuilder()
        /** Number of segments present in the last playlist written to disk. */
        var writtenCount = 0
        var lastWriteElapsedMs = Long.MIN_VALUE
        /** A discontinuity / map change was appended but not yet written. */
        var structuralChangePending = false

        fun clearSegmentFailure() {
            failingSequence = null
            failingAttempts = 0
        }

        fun clearRollback() {
            rollbackEnd = null
            rollbackAdvances = 0
        }
    }
    private val persistedTrackStates = mutableMapOf<String, PersistedTrackState>()
    private val pendingRotationResumes = mutableMapOf<String, RotationResume>()

    /** A segment that cannot be downloaded, held while later segments of the same playlist are tried. */
    private class LookPast(val sequence: Long, val gapBefore: Boolean, val failure: IOException) {
        var probesLeft = MAX_LOOK_PAST_PROBES
    }

    private class GuardedSinkOutputStream(private val delegate: OutputStream) : OutputStream() {
        override fun write(b: Int) {
            try {
                delegate.write(b)
            } catch (e: Exception) {
                throw (e as? StorageSinkException) ?: StorageSinkException("External recording write failed", e)
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            try {
                delegate.write(b, off, len)
            } catch (e: Exception) {
                throw (e as? StorageSinkException) ?: StorageSinkException("External recording write failed", e)
            }
        }

        override fun flush() {
            try {
                delegate.flush()
            } catch (e: Exception) {
                throw (e as? StorageSinkException) ?: StorageSinkException("External recording flush failed", e)
            }
        }

        override fun close() {
            runCatching { delegate.close() }
        }
    }

    private fun writeTrackPlaylist(trackId: String, state: PersistedTrackState, finalize: Boolean) {
        if (state.count <= 0 || state.lines.isEmpty()) return
        val playlistType = if (finalize) "VOD" else "EVENT"
        // Stream the header and the accumulated segment lines straight to disk instead of concatenating
        // them into a fresh (ever-growing) String on every write.
        writeText("$trackId.m3u8") { out ->
            out.append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:")
                .append(state.maxDuration.toString())
                .append("\n#EXT-X-PLAYLIST-TYPE:").append(playlistType)
                .append("\n#EXT-X-MEDIA-SEQUENCE:0\n")
            out.writeChunked(state.lines)
            if (finalize) out.append("#EXT-X-ENDLIST\n")
        }
        state.writtenCount = state.count
        state.lastWriteElapsedMs = elapsedRealtimeClock()
        state.structuralChangePending = false
    }

    /** Writes the in-progress (EVENT) playlist when [PlaylistWriteThrottle] says the on-disk copy is due. */
    private fun maybeWriteTrackPlaylist(trackId: String, state: PersistedTrackState, forced: Boolean = false) {
        // Segments streamed to external (SAF) storage bump the count but have no playlist lines.
        if (state.lines.isEmpty()) return
        val now = elapsedRealtimeClock()
        val msSinceLastWrite = if (state.lastWriteElapsedMs == Long.MIN_VALUE) {
            Long.MAX_VALUE
        } else {
            now - state.lastWriteElapsedMs
        }
        if (PlaylistWriteThrottle.shouldWrite(
                pendingSegments = state.count - state.writtenCount,
                writtenSegments = state.writtenCount,
                msSinceLastWrite = msSinceLastWrite,
                targetDurationMs = state.maxDuration * 1000L,
                forced = forced || state.structuralChangePending,
            )
        ) {
            // M153: In-progress chase-play playlist writes must never abort capture or trigger failover
            // when a Windows reader transiently holds index.m3u8 without FILE_SHARE_DELETE.
            try {
                writeTrackPlaylist(trackId, state, finalize = false)
            } catch (_: IOException) {
                // Leave writtenCount and structuralChangePending unchanged so the next poll retries.
            }
        }
    }

    /** Publishes any throttled-but-unwritten segments of the in-progress playlists (e.g. before a reopen/failover). */
    private fun flushPendingPlaylists() {
        if (!activeDir.isDirectory) return
        for ((trackId, state) in persistedTrackStates) {
            if (state.count > state.writtenCount && state.lines.isNotEmpty()) {
                runCatching { writeTrackPlaylist(trackId, state, finalize = false) }
            }
        }
    }

    private fun finalizeActivePlaylists() {
        if (!activeDir.isDirectory) return
        for ((trackId, state) in persistedTrackStates) {
            if (state.count > 0 && state.lines.isNotEmpty()) {
                for (attempt in 0 until 3) {
                    val ok = runCatching { writeTrackPlaylist(trackId, state, finalize = true) }.isSuccess
                    if (ok) break
                    if (attempt < 2) {
                        try {
                            sleepFn(50L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
            }
        }
    }

    private fun rotateSessionDirIfNeeded(nextMode: String): Boolean {
        if (activeSessionMode.isEmpty()) {
            activeSessionMode = nextMode
            rotatedOnFailover = false
            return false
        }
        val shouldRotate = activeSessionMode != nextMode || (rotatedOnFailover && safOutput == null)
        if (!shouldRotate) {
            rotatedOnFailover = false
            return false
        }
        finalizeActivePlaylists()
        val curDirHasContent = activeDir.listFiles()?.isNotEmpty() == true
        if (curDirHasContent) {
            var candidate: File
            do {
                candidate = File(sessionRoot, "session-${nextSessionIndex++}")
            } while (candidate.exists() || candidate == activeDir)
            activeDir = candidate
        }
        persistedTrackStates.clear()
        activeSessionMode = nextMode
        rotatedOnFailover = false
        return curDirHasContent
    }

    private fun trySwitchToBackupFeed(): Boolean {
        if (feedCandidatesExhausted) return false
        var attempts = 0
        while (attempts++ < 64) {
            val nextReq = runCatching { backupRequestProvider?.invoke() }.getOrNull() ?: break
            if (!triedFeedUrls.add(nextReq.url)) continue
            val nextOrigin = nextReq.url.toHttpUrlOrNull() ?: continue
            // Publish any throttled tail before switching feeds; the old session may be finalized or appended to next.
            flushPendingPlaylists()
            activeRequest = nextReq
            origin = nextOrigin
            hlsChildRefreshRetries.clear()
            pendingRotationResumes.clear()
            // SAF can keep its output stream across a feed switch. Media sequence
            // numbers and signed segment URLs belong to the old origin only.
            persistedTrackStates.values.forEach {
                it.lastCapturedKey = null
                it.nextSequence = null
                it.clearSegmentFailure()
                it.clearRollback()
            }
            rotatedOnFailover = true
            scte35Scanner.onDiscontinuity(elapsedRealtimeClock())
            failoverCount++
            onBackupFailover?.invoke(failoverCount)
            return true
        }
        feedCandidatesExhausted = true
        return false
    }

    private fun maybePublishAdMarkers(nowElapsedMs: Long) {
        val cb = onAdMarkersUpdated ?: return
        val snapshot = scte35Scanner.snapshotMarkers(nowElapsedMs)
        if (snapshot != lastReportedMarkers) {
            lastReportedMarkers = snapshot
            cb.invoke(snapshot)
        }
    }

    fun stop() {
        stopped = true
        active.get()?.cancel()
    }

    fun run(): String {
        if (outputStreamFactory == null) {
            ensureInternalDir()
        }
        var transport = false
        var partIndex = 0
        var openedTsConnections = 0
        var failures = 0
        var localOutageGraceStartMs = Long.MIN_VALUE
        try {
            while (running()) {
                val openedAt = elapsedRealtimeClock()
                val bytesAtOpen = totalBytesWritten
                var reopenOnSafFallback = false
                var lastFailureWasLocalOutage = false
                try {
                    val entry = fetch(origin) { response ->
                        val body = response.body
                        val head = body.source().peek().use { peek ->
                            peek.request(7L)
                            val avail = minOf(7L, peek.buffer.size)
                            if (avail > 0L) peek.readByteArray(avail) else ByteArray(0)
                        }
                        if (head.toString(Charsets.US_ASCII) == "#EXTM3U" ||
                            response.header("Content-Type").orEmpty().contains("mpegurl", true) || origin.encodedPath.endsWith(".m3u8", true)) {
                            if (transport && !rotatedOnFailover) throw CaptureError(msg(CaptureMessageKey.FORMAT_CHANGED, "The provider changed the recording format."), RecordingDetailCodes.STREAM_ERROR)
                            transport = false
                            parsePlaylist(response)
                        } else {
                            val syncOffset = body.source().peek().use { probe ->
                                probe.request(564L)
                                val probeBuf = probe.buffer
                                val maxOffset = minOf(187L, probeBuf.size - 377L)
                                if (maxOffset >= 0L) {
                                    (0L..maxOffset).firstOrNull { off ->
                                        probeBuf[off].toInt() == 0x47 &&
                                            probeBuf[off + 188L].toInt() == 0x47 &&
                                            probeBuf[off + 376L].toInt() == 0x47
                                    } ?: -1L
                                } else {
                                    -1L
                                }
                            }
                            if (syncOffset < 0L)
                                throw CaptureError(msg(CaptureMessageKey.UNSUPPORTED_STREAM, "This channel does not provide a recordable HLS or MPEG-TS stream."), RecordingDetailCodes.STREAM_ERROR)
                            if (syncOffset > 0L) {
                                body.source().skip(syncOffset)
                            }
                            transport = true
                            // M96: Re-anchor SCTE-35 media time on every TS reconnect after the first
                            // so outage duration does not drift ad markers ahead of recorded media.
                            if (openedTsConnections > 0) {
                                scte35Scanner.onDiscontinuity(elapsedRealtimeClock())
                            }
                            openedTsConnections++
                            val extOut = acquireSafOutput()
                            if (extOut != null) {
                                activeSessionMode = "TS"
                                rotatedOnFailover = false
                                try {
                                    copy(body.byteStream(), extOut, checkInternalSpace = false, alignTs188 = true)
                                } catch (sinkErr: StorageSinkException) {
                                    if (!running()) throw sinkErr
                                    closeSafOutput()
                                    safDisabled = true
                                    notifyFallback(msg(CaptureMessageKey.EXTERNAL_FALLBACK, "External storage was unavailable; saved to internal storage."))
                                    if (rotateSessionDirIfNeeded("TS")) partIndex = 0
                                    ensureInternalDir()
                                    // Do not reuse an already-consumed ResponseBody; reopen origin into internal storage.
                                    reopenOnSafFallback = true
                                }
                            } else {
                                if (rotateSessionDirIfNeeded("TS")) partIndex = 0
                                ensureInternalDir()
                                // A reconnect can restart timestamps or change tracks. Give each connection its own media item.
                                val part = File(activeDir, if (partIndex == 0) "stream.ts" else "stream-$partIndex.ts")
                                partIndex++
                                val writtenPartBytes = try {
                                    BufferedOutputStream(part.outputStream(), STREAM_BUFFER_BYTES).use {
                                        copy(body.byteStream(), it, checkInternalSpace = true)
                                    }
                                } catch (t: Throwable) {
                                    if (part.exists() && part.length() == 0L) {
                                        part.delete()
                                        partIndex--
                                    }
                                    throw t
                                }
                                if (writtenPartBytes == 0L && part.exists() && part.length() == 0L) {
                                    part.delete()
                                    partIndex--
                                }
                            }
                            null
                        }
                    }
                    if (reopenOnSafFallback) {
                        failures = 0
                        continue
                    }
                    if (entry != null) {
                        when (capturePlaylists(entry)) {
                            HlsCaptureOutcome.FAILED_OVER -> {
                                failures = 0
                                continue
                            }
                            HlsCaptureOutcome.ROTATE_PLAYLIST -> {
                                flushPendingPlaylists()
                                failures = 0
                                continue
                            }
                            HlsCaptureOutcome.REOPEN_ORIGIN -> {
                                flushPendingPlaylists()
                            }
                            HlsCaptureOutcome.REFRESH_MASTER_AFTER_CHILD_FAILURE -> {
                                flushPendingPlaylists()
                                continue
                            }
                            HlsCaptureOutcome.FAILOVER_EXHAUSTED -> {
                                missedSegments = true
                                if (totalBytesWritten == 0L) {
                                    throw CaptureError(msg(CaptureMessageKey.NO_MEDIA, "The channel sent no media."), RecordingDetailCodes.STREAM_ERROR)
                                }
                                break
                            }
                            HlsCaptureOutcome.ENDED_EARLY -> {
                                // Either media is lost while the packager restarts or the rest never airs.
                                missedSegments = true
                                flushPendingPlaylists()
                                if (totalBytesWritten != earlyEndBytesMark) {
                                    earlyEndBytesMark = totalBytesWritten
                                    earlyEndReopens = 0
                                }
                                if (!reopenAfterEarlyEnd()) break
                                failures = 0
                                continue
                            }
                            HlsCaptureOutcome.ENDED -> break
                        }
                    }
                } catch (failure: IOException) {
                    if (failure is CaptureStoppedException) break
                    if (!running()) {
                        if (!stopped && (failure is StorageSinkException || failure is CaptureError || !transient(failure))) {
                            throw failure
                        }
                        break
                    }
                    val canFailover = failure !is StorageSinkException &&
                        (failure !is CaptureError ||
                            (failure.detailCode != RecordingDetailCodes.NO_SPACE &&
                                failure.detailCode != RecordingDetailCodes.PROTECTED_STREAM))
                    if (!canFailover) throw failure
                    lastFailureWasLocalOutage = isLocalNetworkOutage(failure)
                    if (!lastFailureWasLocalOutage && awaitingRestartAfterEarlyEnd()) {
                        // A finished channel often stops answering; do not hold a connection until endMs for it.
                        if (!reopenAfterEarlyEnd()) break
                        failures = 0
                        localOutageGraceStartMs = Long.MIN_VALUE
                        continue
                    }
                    if (!transient(failure)) {
                        if (trySwitchToBackupFeed()) {
                            failures = 0
                            localOutageGraceStartMs = Long.MIN_VALUE
                            continue
                        }
                        // H15: Keep fail-fast when no media has been written (unusable channel / initial 4xx).
                        // Once media is written, retry non-transient provider hiccups (401/403/509/520-524/HTML 200)
                        // within the outage budget so a brief reconnect glitch does not forfeit the rest of the window.
                        if (totalBytesWritten == 0L) {
                            throw failure
                        }
                    }
                }
                if (!running()) break
                missedSegments = true
                // A slow failed request does not count as a healthy capture.
                if (totalBytesWritten > bytesAtOpen && elapsedRealtimeClock() - openedAt >= 10_000) {
                    failures = 0
                    localOutageGraceStartMs = Long.MIN_VALUE
                }
                if (lastFailureWasLocalOutage) {
                    if (localOutageGraceStartMs == Long.MIN_VALUE) localOutageGraceStartMs = elapsedRealtimeClock()
                } else {
                    localOutageGraceStartMs = Long.MIN_VALUE
                }
                val inLocalOutageGrace = lastFailureWasLocalOutage &&
                    localOutageGraceStartMs != Long.MIN_VALUE &&
                    (elapsedRealtimeClock() - localOutageGraceStartMs) < LOCAL_OUTAGE_GRACE_MS &&
                    withinOutageBudget()
                if (failures >= 2 && !inLocalOutageGrace) {
                    if (trySwitchToBackupFeed()) {
                        failures = 0
                        localOutageGraceStartMs = Long.MIN_VALUE
                        continue
                    }
                    // No backup left: keep reconnecting to the same feed (new part / appended playlist,
                    // never truncating earlier media) until the outage budget or the window runs out.
                    if (!withinOutageBudget()) {
                        if (totalBytesWritten == 0L) {
                            throw CaptureError(msg(CaptureMessageKey.NO_MEDIA, "The channel sent no media."), RecordingDetailCodes.STREAM_ERROR)
                        }
                        break
                    }
                }
                backoff(failures++)
            }
            // The window closed without delivering any media (including < 2 slow attempts before endMs).
            if (!stopped && totalBytesWritten == 0L) {
                throw CaptureError(msg(CaptureMessageKey.NO_MEDIA, "The channel sent no media."), RecordingDetailCodes.STREAM_ERROR)
            }
        } finally {
            finalizeActivePlaylists()
            val finalMarkers = scte35Scanner.finish(elapsedRealtimeClock())
            if (finalMarkers != lastReportedMarkers) {
                runCatching { onAdMarkersUpdated?.invoke(finalMarkers) }
            }
            closeSafOutput()
        }
        return if (missedSegments) msg(CaptureMessageKey.PART_UNAVAILABLE, "Part of the live stream was unavailable.") else ""
    }

    /** True from an early end of the feed until any feed delivers new media. */
    private fun awaitingRestartAfterEarlyEnd(): Boolean =
        earlyEndBytesMark > 0L && totalBytesWritten == earlyEndBytesMark

    /** Moves to a backup feed, or waits before reopening the same one. False once the attempts are used up. */
    private fun reopenAfterEarlyEnd(): Boolean {
        if (trySwitchToBackupFeed()) {
            earlyEndReopens = 0
            return true
        }
        val delayMs = EARLY_END_REOPEN_DELAYS_MS.getOrNull(earlyEndReopens) ?: return false
        earlyEndReopens++
        sleepWhileRunning(delayMs, 100L)
        return true
    }

    private fun ensureInternalDir() {
        if (!activeDir.mkdirs() && !activeDir.isDirectory) {
            throw CaptureError(msg(CaptureMessageKey.STORAGE_UNAVAILABLE, "Recording storage is unavailable."), RecordingDetailCodes.NO_SPACE)
        }
        checkSpace()
    }

    private fun notifyFallback(reason: String) {
        if (!fallbackNotified) {
            fallbackNotified = true
            onStorageFallback?.invoke(reason)
        }
    }

    private fun acquireSafOutput(): OutputStream? {
        if (safDisabled || outputStreamFactory == null) return null
        safOutput?.let { return it }
        if (safAttempted) return null
        safAttempted = true
        val opened = runCatching { outputStreamFactory?.invoke() }.getOrNull()
        if (opened != null) {
            val guarded = GuardedSinkOutputStream(BufferedOutputStream(opened, STREAM_BUFFER_BYTES))
            safOutput = guarded
            return guarded
        }
        safDisabled = true
        notifyFallback(msg(CaptureMessageKey.EXTERNAL_FALLBACK, "External storage was unavailable; saved to internal storage."))
        return null
    }

    private fun closeSafOutput() {
        val stream = safOutput ?: return
        safOutput = null
        runCatching { stream.flush() }
        runCatching { stream.close() }
    }

    private fun transient(e: IOException): Boolean {
        if (e is CaptureError || e is StorageSinkException || e is CaptureStoppedException) return false
        return generateSequence<Throwable>(e) { it.cause }.take(6).any {
            it is TemporaryResponse || it is java.io.InterruptedIOException || it is java.io.EOFException ||
                it is java.net.SocketException || it is java.net.ProtocolException || it is java.net.UnknownHostException ||
                it is StreamResetException || it is ConnectionShutdownException
        }
    }

    private fun sleepWhileRunning(durationMs: Long, stepMs: Long) {
        val until = elapsedRealtimeClock() + durationMs
        while (running()) {
            val remaining = until - elapsedRealtimeClock()
            if (remaining <= 0L) break
            try {
                sleepFn(minOf(stepMs, remaining))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                stopped = true
                active.get()?.cancel()
                return
            }
        }
    }

    private fun backoff(failures: Int) {
        val delayMs = minOf(500L shl failures.coerceIn(0, 4), MAX_RECONNECT_BACKOFF_MS)
        sleepWhileRunning(delayMs, 100L)
    }

    /**
     * True while the current outage (time since media was last written) is shorter than
     * [reconnectOutageBudgetMs]. Any newly written byte restarts the outage clock.
     */
    private fun withinOutageBudget(): Boolean {
        val now = elapsedRealtimeClock()
        if (!hasOutageStart || totalBytesWritten != outageBytesMark) {
            hasOutageStart = true
            outageStartedAtMs = now
            outageBytesMark = totalBytesWritten
        }
        return running() && now - outageStartedAtMs < reconnectOutageBudgetMs
    }

    private fun indexOfSegment(playlist: HlsMediaPlaylist, key: SegmentKey?): Int {
        val base = playlist.baseUri.toHttpUrlOrNull()
        if (key == null || base == null) return -1
        return playlist.segments.indexOfFirst { seg ->
            val resolved = base.resolve(seg.url)?.toString() ?: return@indexOfFirst false
            SegmentKey(resolved, seg.byteRangeOffset, seg.byteRangeLength) == key
        }
    }

    /**
     * A live window that ends slightly before [next] comes from a CDN edge that lags behind the one read
     * earlier. A larger step back, or one that lasts while the window advances, is a restarted sequence.
     */
    private fun isLaggingWindow(playlist: HlsMediaPlaylist, next: Long, advances: Int): Boolean {
        if (playlist.hasEndTag || playlist.segments.isEmpty()) return false
        val shortfall = next - (playlist.mediaSequence + playlist.segments.size)
        return shortfall > 0L && shortfall <= maxOf(playlist.segments.size, MIN_LAG_TOLERANCE_SEGMENTS) &&
            advances < ROLLBACK_CONFIRM_ADVANCES
    }

    /** An already ended playlist that repeats captured media must not be recorded a second time. */
    private fun isRepeatOfEndedMedia(playlist: HlsMediaPlaylist, checkpoint: Long?): Boolean =
        playlist.hasEndTag && awaitingRestartAfterEarlyEnd() &&
            (checkpoint == null || playlist.mediaSequence + playlist.segments.size < checkpoint)

    internal fun resolveInitialTrackNext(
        playlist: HlsMediaPlaylist,
        resume: RotationResume?,
        persistedLastKey: SegmentKey? = null,
    ): Long {
        if (resume != null) {
            val base = playlist.baseUri.toHttpUrlOrNull()
            val lastKey = resume.lastKey
            if (base != null && lastKey != null) {
                val idx = playlist.segments.indexOfFirst { seg ->
                    val resolved = base.resolve(seg.url)?.toString() ?: return@indexOfFirst false
                    SegmentKey(resolved, seg.byteRangeOffset, seg.byteRangeLength) == lastKey
                }
                if (idx >= 0) {
                    return playlist.mediaSequence + idx + 1
                }
            }
            if (resume.nextSeq >= playlist.mediaSequence) {
                return resume.nextSeq
            }
            missedSegments = true
            return playlist.mediaSequence
        }
        // A retry can return a renumbered ENDLIST. If the saved sequence is
        // outside the new window, locate the last written URL and byte range
        // before choosing a fresh start, even for a finished playlist.
        if (persistedLastKey != null) {
            val base = playlist.baseUri.toHttpUrlOrNull()
            if (base != null) {
                val idx = playlist.segments.indexOfFirst { seg ->
                    val resolved = base.resolve(seg.url)?.toString() ?: return@indexOfFirst false
                    SegmentKey(resolved, seg.byteRangeOffset, seg.byteRangeLength) == persistedLastKey
                }
                if (idx >= 0) {
                    return playlist.mediaSequence + idx + 1
                }
            }
            missedSegments = true
            // Reopening a window whose first available segment is already newer than the checkpoint.
            return playlist.mediaSequence
        }
        return playlist.mediaSequence + if (playlist.hasEndTag) 0 else (playlist.segments.size - 1).coerceAtLeast(0)
    }

    private inner class Track(
        val id: String,
        var playlist: HlsMediaPlaylist,
        val allowSafSingleTs: Boolean,
    ) {
        private val state = persistedTrackStates.getOrPut(id) { PersistedTrackState() }
        private val resume = pendingRotationResumes.remove(id)
        // A refreshed manifest can change every signed URL. Resume by sequence when
        // the same feed still contains the checkpoint, including a partially read VOD.
        var next = initialNext(resume?.nextSeq ?: state.nextSequence)
        // If resuming/failing over into an already-populated track, insert an HLS discontinuity before the next segment.
        var gap = state.count > 0
        var lastProgressMs = elapsedRealtimeClock()
        var sequenceResetDetected = false
        var stalled = false
        var targetRotationNeeded = false
        val count: Int get() = state.count
        private var lookPast: LookPast? = null

        private fun initialNext(checkpoint: Long?): Long {
            if (checkpoint != null) {
                val inWindow = checkpoint >= playlist.mediaSequence &&
                    checkpoint - playlist.mediaSequence <= playlist.segments.size
                if (inWindow || isLaggingWindow(playlist, checkpoint, state.rollbackAdvances)) return checkpoint
            }
            if (isRepeatOfEndedMedia(playlist, checkpoint)) {
                val idx = indexOfSegment(playlist, state.lastCapturedKey)
                return playlist.mediaSequence + if (idx >= 0) idx + 1 else playlist.segments.size
            }
            return resolveInitialTrackNext(playlist, resume, state.lastCapturedKey)
        }

        fun checkpointForRotation() {
            pendingRotationResumes[id] = RotationResume(state.lastCapturedKey, next)
        }

        init {
            val upstreamTarget = HlsPlaylistDurationPolicy.initialTargetDurationSec(playlist.targetDurationUs)
            if (state.writtenCount == 0 && upstreamTarget > state.maxDuration) {
                state.maxDuration = upstreamTarget
            }
        }

        fun capture() {
            if (playlist.protectionSchemes != null) {
                throw CaptureError(msg(CaptureMessageKey.STREAM_PROTECTED, "This provider protects the stream against recording."), RecordingDetailCodes.PROTECTED_STREAM)
            }
            val base = playlist.baseUri.toHttpUrlOrNull()
                ?: throw CaptureError(msg(CaptureMessageKey.INVALID_HLS_LOCATION, "Invalid HLS playlist location."), RecordingDetailCodes.STREAM_ERROR)
            // Only treat a strictly backward media-sequence rollback as a sequence reset;
            // `mediaSequence + segments.size == next` simply means no new segment has published yet.
            val windowEnd = playlist.mediaSequence + playlist.segments.size
            if (windowEnd >= next) {
                state.clearRollback()
            } else if (!playlist.hasEndTag && playlist.segments.isNotEmpty()) {
                val previousEnd = state.rollbackEnd
                if (previousEnd != null && windowEnd > previousEnd) state.rollbackAdvances++
                state.rollbackEnd = windowEnd
                // Every segment of a lagging window is already captured, so the loop below skips all of them.
                if (!isLaggingWindow(playlist, next, state.rollbackAdvances)) {
                    missedSegments = true
                    gap = true
                    sequenceResetDetected = true
                    val capturedIdx = indexOfSegment(playlist, state.lastCapturedKey)
                    next = if (capturedIdx >= 0) playlist.mediaSequence + capturedIdx + 1 else windowEnd - 1
                    state.nextSequence = next
                    state.clearSegmentFailure()
                    state.clearRollback()
                }
            }
            if (next < playlist.mediaSequence) { missedSegments = true; gap = true; next = playlist.mediaSequence }
            val upstreamTargetSec = HlsPlaylistDurationPolicy.initialTargetDurationSec(playlist.targetDurationUs)
            if (HlsPlaylistDurationPolicy.requiresPlaylistRotationForLargerTarget(state.maxDuration, state.writtenCount, upstreamTargetSec)) {
                rotatedOnFailover = true
                targetRotationNeeded = true
                return
            }
            if (state.writtenCount == 0 && upstreamTargetSec > state.maxDuration) {
                state.maxDuration = upstreamTargetSec
            }
            try {
                saveNewSegments(base)
                val blocked = lookPast
                if (blocked != null && !targetRotationNeeded) throw blocked.failure
            } catch (e: IOException) {
                // Nothing after the failing segment could be saved: retry from it on the next pass.
                val blocked = lookPast
                if (blocked != null) {
                    next = blocked.sequence
                    gap = blocked.gapBefore
                }
                throw e
            } finally {
                lookPast = null
            }
            if (targetRotationNeeded) return
            // Time-based flush even when this poll brought no new segment, so a throttled tail never
            // stays invisible to chase-play for longer than the staleness bound.
            maybeWriteTrackPlaylist(id, state)
            if (!playlist.hasEndTag && elapsedRealtimeClock() - lastProgressMs >
                maxOf(45_000L, playlist.targetDurationUs / 1000 * 4)
            ) {
                missedSegments = true
                stalled = true
            }
        }

        /**
         * Rethrows [failure] until segment [seq] has used up its retries and no backup feed is left. After
         * that it returns, so that capture can look for a later segment that still downloads.
         */
        private fun onSegmentFailure(seq: Long, failure: IOException) {
            if (!running() || !isSegmentUnavailable(failure)) throw failure
            if (lookPast != null) {
                state.probedUpToSequence = seq + 1
                next = seq + 1
                return
            }
            if (state.failingSequence != seq) {
                state.failingSequence = seq
                state.failingAttempts = 0
                state.probedUpToSequence = seq + 1
            }
            state.failingAttempts++
            if (state.failingAttempts <= SEGMENT_ATTEMPTS_BEFORE_SKIP || !feedCandidatesExhausted) throw failure
            lookPast = LookPast(seq, gap, failure)
            missedSegments = true
            gap = true
            next = seq + 1
        }

        private fun onSegmentSaved() {
            lookPast = null
            state.clearSegmentFailure()
        }

        private fun saveNewSegments(base: HttpUrl) {
            for ((index, segment) in playlist.segments.withIndex()) {
                val seq = playlist.mediaSequence + index
                if (seq < next || !running()) {
                    next = maxOf(next, seq + 1)
                    continue
                }
                if (segment.hasGapTag) { missedSegments = true; gap = true; next = seq + 1; continue }
                val blocked = lookPast
                if (blocked != null) {
                    if (seq < state.probedUpToSequence) {
                        next = seq + 1
                        continue
                    }
                    if (blocked.probesLeft-- <= 0) return
                }
                requireClear(segment.encryptionKey)
                if (allowSafSingleTs && !safDisabled && outputStreamFactory != null) {
                    if (segment.initializationSegment == null) {
                        val extOut = acquireSafOutput()
                        if (extOut != null) {
                            val url = base.resolve(segment.url)
                                ?: throw CaptureError(msg(CaptureMessageKey.INVALID_HLS_SEGMENT, "Invalid HLS segment."), RecordingDetailCodes.STREAM_ERROR)
                            val wroteExternal = try {
                                if (gap && state.count > 0) {
                                    scte35Scanner.onDiscontinuity(elapsedRealtimeClock())
                                }
                                saveSegmentToSaf(url, segment.byteRangeOffset, segment.byteRangeLength, extOut)
                                true
                            } catch (_: PartialExternalSegmentException) {
                                if (!running()) throw CaptureStoppedException()
                                missedSegments = true
                                gap = true
                                next = seq + 1
                                if (lookPast != null) state.probedUpToSequence = next
                                continue
                            } catch (sinkErr: StorageSinkException) {
                                if (!running()) throw sinkErr
                                closeSafOutput()
                                safDisabled = true
                                notifyFallback(msg(CaptureMessageKey.EXTERNAL_FALLBACK, "External storage was unavailable; saved to internal storage."))
                                false
                            } catch (segmentErr: IOException) {
                                onSegmentFailure(seq, segmentErr)
                                continue
                            }
                            if (wroteExternal) {
                                onSegmentSaved()
                                gap = false
                                state.count++
                                state.lastCapturedKey = SegmentKey(url.toString(), segment.byteRangeOffset, segment.byteRangeLength)
                                next = seq + 1
                                state.nextSequence = next
                                lastProgressMs = elapsedRealtimeClock()
                                continue
                            }
                        }
                    } else if (safOutput != null) {
                        closeSafOutput()
                        safDisabled = true
                        notifyFallback(msg(CaptureMessageKey.FRAGMENTED_HLS_FALLBACK, "Fragmented HLS stream saved to internal storage."))
                    } else {
                        safDisabled = true
                        notifyFallback(msg(CaptureMessageKey.FRAGMENTED_HLS_FALLBACK, "Fragmented HLS stream saved to internal storage."))
                    }
                }
                val roundedSegSec = HlsPlaylistDurationPolicy.effectiveSegmentDurationSec(segment.durationUs)
                if (HlsPlaylistDurationPolicy.requiresPlaylistRotationForLargerTarget(state.maxDuration, state.writtenCount, roundedSegSec)) {
                    // RFC 8216 §6.2.1: never increase #EXT-X-TARGETDURATION after a playlist is published; rotate first.
                    next = seq
                    rotatedOnFailover = true
                    targetRotationNeeded = true
                    return
                }
                if (state.writtenCount == 0) {
                    state.maxDuration = maxOf(state.maxDuration, roundedSegSec)
                }
                ensureInternalDir()
                val map = segment.initializationSegment?.let { init ->
                    requireClear(init.encryptionKey)
                    val url = base.resolve(init.url)
                        ?: throw CaptureError(msg(CaptureMessageKey.INVALID_HLS_INIT, "Invalid HLS initialization segment."), RecordingDetailCodes.STREAM_ERROR)
                    state.mapFiles.getOrPut(Triple(url.toString(), init.byteRangeOffset, init.byteRangeLength)) {
                        "$id-init-${state.mapFiles.size}.mp4".also { saveSegment(url, init.byteRangeOffset, init.byteRangeLength, it) }
                    }
                }
                val ext = if (map != null) "m4s" else "ts"
                val name = "$id-${state.count}.$ext"
                val url = base.resolve(segment.url)
                    ?: throw CaptureError(msg(CaptureMessageKey.INVALID_HLS_SEGMENT, "Invalid HLS segment."), RecordingDetailCodes.STREAM_ERROR)
                if (gap && state.count > 0) {
                    scte35Scanner.onDiscontinuity(elapsedRealtimeClock())
                }
                try {
                    saveSegment(url, segment.byteRangeOffset, segment.byteRangeLength, name)
                } catch (segmentErr: IOException) {
                    onSegmentFailure(seq, segmentErr)
                    continue
                }
                onSegmentSaved()
                val discontinuity = playlist.discontinuitySequence + segment.relativeDiscontinuitySequence
                if (state.lastDiscontinuity != null && (gap || state.lastDiscontinuity != discontinuity)) {
                    state.lines.append("#EXT-X-DISCONTINUITY\n")
                    state.structuralChangePending = true
                }
                gap = false
                state.lastDiscontinuity = discontinuity
                if (map != state.lastMap && map != null) {
                    state.lines.append("#EXT-X-MAP:URI=\"$map\"\n")
                    state.structuralChangePending = true
                }
                state.lastMap = map
                val seconds = segment.durationUs / 1_000_000.0
                state.lines.append(String.format(Locale.US, "#EXTINF:%.6f,\n%s\n", seconds, name))
                state.count++
                state.lastCapturedKey = SegmentKey(url.toString(), segment.byteRangeOffset, segment.byteRangeLength)
                next = seq + 1
                state.nextSequence = next
                lastProgressMs = elapsedRealtimeClock()
                maybeWriteTrackPlaylist(id, state)
            }
        }
    }

    /** The provider answered, but cannot deliver this segment: missing, empty, cut short or a server error. */
    private fun isSegmentUnavailable(e: IOException): Boolean = when (e) {
        is TemporaryResponse -> e.code == 404 || e.code == 410 || e.code >= 500
        is java.io.EOFException, is java.net.ProtocolException -> true
        else -> false
    }

    private var masterDefinitions: Map<String, String> = emptyMap()

    private fun capturePlaylists(entry: HlsPlaylist): HlsCaptureOutcome {
        masterDefinitions = (entry as? HlsMultivariantPlaylist)?.definitions.orEmpty()
        val tracks = mutableListOf<Track>()
        if (entry is HlsMediaPlaylist) {
            rotateSessionDirIfNeeded("HLS_SINGLE")
            tracks += Track("index", entry, allowSafSingleTs = outputStreamFactory != null && !safDisabled)
        } else {
            val master = entry as? HlsMultivariantPlaylist
                ?: throw CaptureError(msg(CaptureMessageKey.UNSUPPORTED_HLS, "Unsupported HLS playlist."), RecordingDetailCodes.STREAM_ERROR)
            val variant = master.variants.filter { !it.isTrickPlay }
                .maxByOrNull { it.bandwidth }
                ?: throw CaptureError(msg(CaptureMessageKey.NO_HLS_VARIANT, "No playable HLS variant."), RecordingDetailCodes.STREAM_ERROR)
            val audio = selectMasterAudioRendition(master, variant)
            val singleTrack = audio == null
            if (!singleTrack && (outputStreamFactory != null || safOutput != null)) {
                closeSafOutput()
                safDisabled = true
                notifyFallback(msg(CaptureMessageKey.MULTITRACK_HLS_FALLBACK, "Multi-track HLS stream saved to internal storage."))
            }
            rotateSessionDirIfNeeded(if (singleTrack) "HLS_SINGLE" else "HLS_DUAL")
            tracks += Track(if (singleTrack) "index" else "video", media(variant.url.toString()), allowSafSingleTs = singleTrack && outputStreamFactory != null && !safDisabled)
            if (audio != null) tracks += Track("audio", media(audio.url.toString()), allowSafSingleTs = false)
        }
        var failures = 0
        var outageStartedMs = Long.MIN_VALUE
        var firstPass = true
        var pendingFailure = false
        val originStr = origin.toString()
        while (running()) {
            pendingFailure = false
            var localOutage = false
            for (track in tracks) {
                try {
                    if (!firstPass && !track.playlist.hasEndTag) track.playlist = media(track.playlist.baseUri)
                    val previousCount = track.count
                    track.capture()
                    if (track.count > previousCount) {
                        hlsChildRefreshRetries.remove(track.id)
                    }
                    if (track.targetRotationNeeded) {
                        tracks.forEach { it.checkpointForRotation() }
                        return HlsCaptureOutcome.ROTATE_PLAYLIST
                    }
                    if (track.sequenceResetDetected || track.stalled) {
                        track.sequenceResetDetected = false
                        track.stalled = false
                        return HlsCaptureOutcome.REOPEN_ORIGIN
                    }
                } catch (e: IOException) {
                    if (e is CaptureStoppedException || !running()) break
                    val derivedTrackUrl = track.playlist.baseUri != originStr
                    val protectedOrNoSpace = e is CaptureError &&
                        (e.detailCode == RecordingDetailCodes.NO_SPACE || e.detailCode == RecordingDetailCodes.PROTECTED_STREAM)
                    if (e is StorageSinkException || protectedOrNoSpace) {
                        throw e
                    }
                    if (!transient(e) && !derivedTrackUrl) {
                        if (trySwitchToBackupFeed()) {
                            return HlsCaptureOutcome.FAILED_OVER
                        }
                        if (totalBytesWritten == 0L) {
                            throw e
                        }
                        missedSegments = true
                        return HlsCaptureOutcome.REOPEN_ORIGIN
                    }
                    if (!transient(e) && derivedTrackUrl) {
                        // B-M2: A fresh master on the current origin can renew an expiring signed child URL.
                        // Attempt bounded master refreshes before failing over to a backup feed.
                        missedSegments = true
                        val retries = hlsChildRefreshRetries[track.id] ?: 0
                        if (retries < 2) {
                            hlsChildRefreshRetries[track.id] = retries + 1
                            backoff(retries)
                            return HlsCaptureOutcome.REFRESH_MASTER_AFTER_CHILD_FAILURE
                        }
                        if (trySwitchToBackupFeed()) return HlsCaptureOutcome.FAILED_OVER
                        if (totalBytesWritten > 0L && withinOutageBudget()) {
                            hlsChildRefreshRetries[track.id] = 0
                            return HlsCaptureOutcome.REOPEN_ORIGIN
                        }
                        return HlsCaptureOutcome.FAILOVER_EXHAUSTED
                    }
                    localOutage = localOutage || isLocalNetworkOutage(e)
                    pendingFailure = true
                }
            }
            firstPass = false
            if (tracks.size == 2 && tracks.all { it.count > 0 } && !File(activeDir, "index.m3u8").isFile) {
                ensureInternalDir()
                writeText("index.m3u8", "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"a\"\nvideo.m3u8\n")
            }
            if (!localOutage) outageStartedMs = Long.MIN_VALUE
            if (pendingFailure) {
                val now = elapsedRealtimeClock()
                if (localOutage && outageStartedMs == Long.MIN_VALUE) outageStartedMs = now
                val inGrace = localOutage &&
                    outageStartedMs != Long.MIN_VALUE &&
                    now - outageStartedMs < LOCAL_OUTAGE_GRACE_MS &&
                    withinOutageBudget()
                if (failures >= 2 && !inGrace) {
                    return when {
                        trySwitchToBackupFeed() -> HlsCaptureOutcome.FAILED_OVER
                        // No backup left: re-open the same origin (fresh master / child URLs) and keep
                        // appending to the existing playlists while the outage budget lasts.
                        withinOutageBudget() -> HlsCaptureOutcome.REOPEN_ORIGIN
                        else -> HlsCaptureOutcome.FAILOVER_EXHAUSTED
                    }
                }
                backoff(failures++)
                continue
            }
            failures = 0
            if (tracks.all { it.playlist.hasEndTag }) {
                // All published segments were consumed. A packager that restarts mid-programme also writes an
                // end tag, so only trust it close to the end of the recording window.
                return if (endMs - wallClock() > EARLY_END_LEAD_MS) HlsCaptureOutcome.ENDED_EARLY else HlsCaptureOutcome.ENDED
            }
            val poll = (tracks.minOf { it.playlist.targetDurationUs } / 2000L).coerceIn(500L, 5000L)
            sleepWhileRunning(poll, 150L)
        }
        if (pendingFailure) missedSegments = true
        return HlsCaptureOutcome.ENDED
    }

    private fun requireClear(key: HlsEncryptionKey?) {
        if (key != null && !key.method.equals("NONE", ignoreCase = true))
            throw CaptureError(msg(CaptureMessageKey.ENCRYPTED_HLS, "Encrypted HLS streams are unavailable for recording."), RecordingDetailCodes.PROTECTED_STREAM)
    }

    private fun media(url: String): HlsMediaPlaylist = fetch(url.toHttpUrlOrNull()
        ?: throw CaptureError(msg(CaptureMessageKey.INVALID_PLAYLIST_URL, "Invalid playlist URL."), RecordingDetailCodes.STREAM_ERROR)) { response ->
            parsePlaylist(response, masterDefinitions) as? HlsMediaPlaylist
                ?: throw CaptureError(msg(CaptureMessageKey.EXPECTED_MEDIA_PLAYLIST, "Expected an HLS media playlist."), RecordingDetailCodes.STREAM_ERROR)
        }

    private fun parsePlaylist(response: Response, inherited: Map<String, String> = emptyMap()): HlsPlaylist {
        val source = response.body.source()
        if (source.request(4L * 1024 * 1024 + 1)) throw CaptureError(msg(CaptureMessageKey.PLAYLIST_TOO_LARGE, "The HLS playlist is too large."), RecordingDetailCodes.STREAM_ERROR)
        val text = source.readByteArray().toString(Charsets.UTF_8)
        return try {
            HlsManifestParser.parse(response.request.url.toString(), text, inherited)
        } catch (_: HlsManifestParseException) {
            throw CaptureError(msg(CaptureMessageKey.UNSUPPORTED_HLS, "Unsupported HLS playlist."), RecordingDetailCodes.STREAM_ERROR)
        }
    }

    private fun running() = !stopped && wallClock() < endMs
    private fun checkSpace() {
        lastDiskCheckElapsedMs = elapsedRealtimeClock()
        when (
            RecordingDiskSpacePolicy.evaluate(
                usableBytes = activeDir.usableSpace,
                warnThresholdBytes = warnThresholdBytes,
                stopThresholdBytes = stopThresholdBytes,
            )
        ) {
            RecordingDiskSpacePolicy.Status.OK -> Unit
            RecordingDiskSpacePolicy.Status.WARN -> {
                if (!diskWarningSent) {
                    diskWarningSent = true
                    onDiskSpaceWarning?.invoke()
                }
            }
            RecordingDiskSpacePolicy.Status.STOP_PARTIAL -> {
                throw CaptureError(msg(CaptureMessageKey.LOW_STORAGE, "Recording stopped because device storage is low."), RecordingDetailCodes.NO_SPACE)
            }
        }
    }

    private inline fun <T> fetch(url: HttpUrl, range: String? = null, read: (Response) -> T): T {
        if (!running()) throw CaptureStoppedException()
        val sameOrigin = url.scheme.equals(origin.scheme, ignoreCase = true) &&
            url.host.equals(origin.host, ignoreCase = true) &&
            url.port == origin.port
        val sameHostAndPort = url.host.equals(origin.host, ignoreCase = true) && url.port == origin.port
        val sanitizedHeaders = IptvHttpSecurity.sanitizeRequestHeaders(
            userAgent = activeRequest.userAgent,
            headers = if (sameOrigin) activeRequest.headers else emptyMap(),
        )
        val builder = Request.Builder().url(url)
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = activeRequest.allowPrivateLan && sameHostAndPort,
                    rootOriginHost = origin.host,
                ),
            )
        for ((k, v) in sanitizedHeaders) {
            builder.header(k, v)
        }
        if (range != null) builder.header("Range", range)
        val call = client.newCall(builder.build())
        active.set(call)
        try {
            if (!running()) throw CaptureStoppedException()
            return call.execute().use { response ->
                if (response.code in RETRYABLE_HTTP_CODES ||
                    ((response.code == 404 || response.code == 410) && url != origin)) throw TemporaryResponse(response.code)
                if (!response.isSuccessful) throw CaptureError(msg(CaptureMessageKey.HTTP_ERROR, "Provider returned HTTP ${response.code}.", response.code), RecordingDetailCodes.STREAM_ERROR)
                if (range != null && (response.code != 206 || !matchesSegmentRange(range, response.headers.values("Content-Range").singleOrNull()))) throw CaptureError(msg(CaptureMessageKey.BYTE_RANGE_ERROR, "Provider did not honor a segment byte range."), RecordingDetailCodes.STREAM_ERROR)
                read(response)
            }
        } finally { active.compareAndSet(call, null) }
    }

    private fun canSpillExternalSegmentToDisk(expectedBytes: Long): Boolean {
        val dirReady = sessionRoot.isDirectory || sessionRoot.mkdirs()
        if (!dirReady) return false
        val requiredHeadroom = maxOf(64L * 1024L * 1024L, expectedBytes.coerceAtLeast(0L) + 16L * 1024L * 1024L)
        return sessionRoot.usableSpace >= requiredHeadroom
    }

    private fun copyDiskSpillToExternal(spillFile: File, extOut: OutputStream): Long {
        var committed = 0L
        var sinceFlush = 0
        var lastFlushMs = elapsedRealtimeClock()
        val tsCarry = ByteArray(188)
        var tsCarryLen = 0
        spillFile.inputStream().use { fis ->
            while (running()) {
                val n = fis.read(buffer)
                if (n < 0) break
                var pos = 0
                var rem = n
                val nowElapsed = elapsedRealtimeClock()
                if (tsCarryLen > 0) {
                    val take = minOf(188 - tsCarryLen, rem)
                    System.arraycopy(buffer, pos, tsCarry, tsCarryLen, take)
                    tsCarryLen += take
                    pos += take
                    rem -= take
                    if (tsCarryLen == 188) {
                        extOut.write(tsCarry, 0, 188)
                        scte35Scanner.feed(tsCarry, 0, 188, nowElapsed)
                        committed += 188L
                        sinceFlush += 188
                        tsCarryLen = 0
                    }
                }
                val alignedLen = rem - (rem % 188)
                if (alignedLen > 0) {
                    extOut.write(buffer, pos, alignedLen)
                    scte35Scanner.feed(buffer, pos, alignedLen, nowElapsed)
                    committed += alignedLen.toLong()
                    sinceFlush += alignedLen
                    pos += alignedLen
                    rem -= alignedLen
                }
                if (rem > 0) {
                    System.arraycopy(buffer, pos, tsCarry, 0, rem)
                    tsCarryLen = rem
                }
                if (sinceFlush >= CHASE_FLUSH_BYTES || (sinceFlush > 0 && nowElapsed - lastFlushMs >= CHASE_FLUSH_INTERVAL_MS)) {
                    extOut.flush()
                    totalBytesWritten += sinceFlush
                    onBytesWritten?.invoke(totalBytesWritten)
                    maybePublishAdMarkers(nowElapsed)
                    sinceFlush = 0
                    lastFlushMs = nowElapsed
                }
            }
        }
        if (sinceFlush > 0) {
            extOut.flush()
            totalBytesWritten += sinceFlush
            onBytesWritten?.invoke(totalBytesWritten)
            maybePublishAdMarkers(elapsedRealtimeClock())
        }
        return committed
    }

    private fun saveSegmentToSaf(url: HttpUrl, byteRangeOffset: Long, byteRangeLength: Long, extOut: OutputStream) {
        val length = byteRangeLength
        val range = if (length == -1L) null else "bytes=$byteRangeOffset-${byteRangeOffset + length - 1}"
        fetch(url, range) { response ->
            val body = response.body
            val expected = if (range != null) length else body.contentLength()
            val input = body.byteStream()

            // Stage oversized segments to a temporary local spill file when disk headroom permits so
            // incomplete downloads never leak partial prefixes into external/NAS TS output.
            val extTmp = File(sessionRoot, "ext-seg.tmp")
            var spillOut: BufferedOutputStream? = null
            var spilledToDisk = false
            var directTsMode = false
            var directCommitted = 0L
            var directSinceFlush = 0L
            val tsCarry = ByteArray(188)
            var tsCarryLen = 0
            val stageLimit = if (expected > RETAINED_SEGMENT_BYTES && canSpillExternalSegmentToDisk(expected)) {
                RETAINED_SEGMENT_BYTES
            } else MAX_SAF_HLS_SEGMENT_BYTES
            val staged = if (expected > stageLimit) {
                null
            } else {
                val existing = safSegmentBuffer
                if (existing != null) {
                    existing.reset()
                    existing
                } else {
                    val initialCap = if (expected in 1..MAX_SAF_HLS_SEGMENT_BYTES) expected.toInt() else STREAM_BUFFER_BYTES
                    DirectByteArrayOutputStream(initialCap).also { safSegmentBuffer = it }
                }
            }
            var written = 0L

            fun emitTsAlignedDirect(src: ByteArray, off: Int, len: Int) {
                var pos = off
                var rem = len
                val nowElapsed = elapsedRealtimeClock()
                if (tsCarryLen > 0) {
                    val need = 188 - tsCarryLen
                    val take = minOf(need, rem)
                    System.arraycopy(src, pos, tsCarry, tsCarryLen, take)
                    tsCarryLen += take
                    pos += take
                    rem -= take
                    if (tsCarryLen == 188) {
                        extOut.write(tsCarry, 0, 188)
                        scte35Scanner.feed(tsCarry, 0, 188, nowElapsed)
                        directCommitted += 188L
                        directSinceFlush += 188L
                        tsCarryLen = 0
                    }
                }
                val alignedLen = rem - (rem % 188)
                if (alignedLen > 0) {
                    extOut.write(src, pos, alignedLen)
                    scte35Scanner.feed(src, pos, alignedLen, nowElapsed)
                    directCommitted += alignedLen.toLong()
                    directSinceFlush += alignedLen.toLong()
                    pos += alignedLen
                    rem -= alignedLen
                }
                if (rem > 0) {
                    System.arraycopy(src, pos, tsCarry, 0, rem)
                    tsCarryLen = rem
                }
            }

            try {
                if (staged == null) {
                    if (canSpillExternalSegmentToDisk(expected)) {
                        spillOut = BufferedOutputStream(extTmp.outputStream(), STREAM_BUFFER_BYTES)
                        spilledToDisk = true
                    } else {
                        directTsMode = true
                    }
                }
                try {
                    while (running()) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        checkTransportPackets(buffer, n, written)
                        written += n
                        when {
                            spilledToDisk -> {
                                spillOut!!.write(buffer, 0, n)
                            }
                            directTsMode -> {
                                emitTsAlignedDirect(buffer, 0, n)
                                if (directSinceFlush >= CHASE_FLUSH_BYTES) {
                                    extOut.flush()
                                    directSinceFlush = 0L
                                }
                            }
                            staged != null && staged.size() + n <= MAX_SAF_HLS_SEGMENT_BYTES -> {
                                staged.write(buffer, 0, n)
                            }
                            else -> {
                                val stagedCount = staged?.rawCount() ?: 0
                                val stagedBuf = staged?.rawBuffer()
                                if (canSpillExternalSegmentToDisk(maxOf(expected, written))) {
                                    spillOut = BufferedOutputStream(extTmp.outputStream(), STREAM_BUFFER_BYTES)
                                    if (staged != null && stagedCount > 0) staged.writeTo(spillOut)
                                    staged?.reset()
                                    spillOut!!.write(buffer, 0, n)
                                    spilledToDisk = true
                                } else {
                                    directTsMode = true
                                    if (stagedBuf != null && stagedCount > 0) emitTsAlignedDirect(stagedBuf, 0, stagedCount)
                                    staged?.reset()
                                    emitTsAlignedDirect(buffer, 0, n)
                                    if (directSinceFlush >= CHASE_FLUSH_BYTES) {
                                        extOut.flush()
                                        directSinceFlush = 0L
                                    }
                                }
                            }
                        }
                    }
                } catch (readErr: Exception) {
                    if (readErr is StorageSinkException) throw readErr
                    if (directTsMode && directCommitted > 0L) {
                        runCatching { extOut.flush() }
                        totalBytesWritten += directCommitted
                        onBytesWritten?.invoke(totalBytesWritten)
                        throw PartialExternalSegmentException(
                            "External HLS segment read failed after $directCommitted bytes",
                            readErr,
                        )
                    }
                    throw readErr
                }
                spillOut?.flush()
                spillOut?.close()
                spillOut = null

                val complete = written >= 188L && written % 188L == 0L && (expected < 0L || written == expected) && running()
                if (!complete) {
                    if (directTsMode && directCommitted > 0L) {
                        runCatching { extOut.flush() }
                        totalBytesWritten += directCommitted
                        onBytesWritten?.invoke(totalBytesWritten)
                        if (!running()) throw CaptureStoppedException()
                        throw PartialExternalSegmentException("External HLS segment truncated after $directCommitted bytes")
                    }
                    if (!running()) throw CaptureStoppedException()
                    throw java.io.EOFException("Incomplete segment")
                }

                when {
                    spilledToDisk -> {
                        val alignedExpected = written - (written % 188L)
                        val committed = copyDiskSpillToExternal(extTmp, extOut)
                        if (committed != alignedExpected) {
                            throw PartialExternalSegmentException("Interrupted while committing staged HLS segment")
                        }
                    }
                    directTsMode -> {
                        // Discard any trailing sub-188-byte incomplete TS packet rather than corrupting alignment.
                        tsCarryLen = 0
                        extOut.flush()
                        totalBytesWritten += directCommitted
                        onBytesWritten?.invoke(totalBytesWritten)
                        maybePublishAdMarkers(elapsedRealtimeClock())
                    }
                    else -> {
                        val stagedCount = staged?.rawCount() ?: 0
                        val alignedLen = stagedCount - (stagedCount % 188)
                        if (staged != null && alignedLen > 0) {
                            if (alignedLen == stagedCount) {
                                staged.writeTo(extOut)
                            } else {
                                extOut.write(staged.rawBuffer(), 0, alignedLen)
                            }
                            val nowElapsed = elapsedRealtimeClock()
                            scte35Scanner.feed(staged.rawBuffer(), 0, alignedLen, nowElapsed)
                            extOut.flush()
                            totalBytesWritten += alignedLen.toLong()
                            onBytesWritten?.invoke(totalBytesWritten)
                            maybePublishAdMarkers(nowElapsed)
                        }
                    }
                }
            } finally {
                runCatching { spillOut?.close() }
                if ((staged?.rawBuffer()?.size ?: 0) > RETAINED_SEGMENT_BYTES) safSegmentBuffer = null
                if (extTmp.exists()) runCatching { extTmp.delete() }
            }
        }
    }

    private fun saveSegment(url: HttpUrl, byteRangeOffset: Long, byteRangeLength: Long, name: String) {
        val length = byteRangeLength
        val range = if (length == -1L) null else "bytes=$byteRangeOffset-${byteRangeOffset + length - 1}"
        val tmp = File(activeDir, "segment.tmp")
        try {
            val expected = fetch(url, range) { response ->
                val body = response.body
                // Login and quota pages sometimes arrive with status 200 and even a video MIME.
                // Sniff the bytes before publishing or counting either a map or a segment.
                // HLS also supports fMP4, packed audio and captions, so do not require TS sync.
                val prefix = response.peekBody(512L).bytes()
                // A whitespace-only prefix can hide a document beyond the bounded sniff window.
                if (HttpRangeTransferEngine.isNonMediaPayloadPrefix(prefix, prefix.size, rejectBlank = true)) {
                    throw java.net.ProtocolException("Provider returned a document instead of HLS media")
                }
                BufferedOutputStream(tmp.outputStream(), STREAM_BUFFER_BYTES).use {
                    copy(body.byteStream(), it, checkInternalSpace = true, reportProgress = false, feedScte35 = false)
                }
                if (range != null) length else body.contentLength()
            }
            if (!running()) throw CaptureStoppedException()
            if (tmp.length() == 0L || (expected >= 0 && tmp.length() != expected)) throw java.io.EOFException("Incomplete segment")
            val segLen = tmp.length()
            val dest = File(activeDir, name)
            moveReplacing(tmp, dest)
            // M96: Feed committed segment bytes to SCTE-35 scanner only after completeness check passes.
            if (name.endsWith(".ts", ignoreCase = true)) {
                val nowElapsed = elapsedRealtimeClock()
                runCatching {
                    dest.inputStream().use { segIn ->
                        while (true) {
                            val r = segIn.read(buffer)
                            if (r < 0) break
                            scte35Scanner.feed(buffer, 0, r, nowElapsed)
                        }
                    }
                }
                maybePublishAdMarkers(nowElapsed)
            }
            totalBytesWritten += segLen
            onBytesWritten?.invoke(totalBytesWritten)
        } finally { tmp.delete() }
    }

    private fun copy(
        input: InputStream,
        output: OutputStream,
        checkInternalSpace: Boolean = true,
        reportProgress: Boolean = true,
        alignTs188: Boolean = false,
        feedScte35: Boolean = true,
    ): Long {
        var sinceCheck = 0
        var sinceFlush = 0
        var lastFlushMs = elapsedRealtimeClock()
        var written = 0L
        val tsCarry = if (alignTs188) ByteArray(188) else null
        var tsCarryLen = 0
        if (checkInternalSpace) checkSpace()
        while (running()) {
            val n = input.read(buffer)
            if (n < 0) break
            val nowElapsed = elapsedRealtimeClock()
            val emitted: Int
            if (tsCarry != null) {
                var pos = 0
                var rem = n
                var chunkEmitted = 0
                if (tsCarryLen > 0) {
                    val take = minOf(188 - tsCarryLen, rem)
                    System.arraycopy(buffer, pos, tsCarry, tsCarryLen, take)
                    tsCarryLen += take
                    pos += take
                    rem -= take
                    if (tsCarryLen == 188) {
                        output.write(tsCarry, 0, 188)
                        if (feedScte35) scte35Scanner.feed(tsCarry, 0, 188, nowElapsed)
                        chunkEmitted += 188
                        tsCarryLen = 0
                    }
                }
                val alignedLen = rem - (rem % 188)
                if (alignedLen > 0) {
                    output.write(buffer, pos, alignedLen)
                    if (feedScte35) scte35Scanner.feed(buffer, pos, alignedLen, nowElapsed)
                    chunkEmitted += alignedLen
                    pos += alignedLen
                    rem -= alignedLen
                }
                if (rem > 0) {
                    System.arraycopy(buffer, pos, tsCarry, 0, rem)
                    tsCarryLen = rem
                }
                emitted = chunkEmitted
            } else {
                output.write(buffer, 0, n)
                if (feedScte35) scte35Scanner.feed(buffer, 0, n, nowElapsed)
                emitted = n
            }
            written += emitted
            sinceCheck += emitted
            sinceFlush += emitted
            if (sinceFlush >= CHASE_FLUSH_BYTES || (sinceFlush > 0 && nowElapsed - lastFlushMs >= CHASE_FLUSH_INTERVAL_MS)) {
                output.flush()
                if (reportProgress) {
                    totalBytesWritten += sinceFlush
                    onBytesWritten?.invoke(totalBytesWritten)
                    maybePublishAdMarkers(nowElapsed)
                }
                sinceFlush = 0
                lastFlushMs = nowElapsed
            }
            if (checkInternalSpace &&
                (sinceCheck >= 1024 * 1024 || lastDiskCheckElapsedMs == Long.MIN_VALUE || nowElapsed - lastDiskCheckElapsedMs >= diskSpaceCheckIntervalMs)
            ) {
                checkSpace()
                sinceCheck = 0
            }
        }
        if (sinceFlush > 0) {
            output.flush()
            if (reportProgress) {
                totalBytesWritten += sinceFlush
                onBytesWritten?.invoke(totalBytesWritten)
            }
        }
        return written
    }

    private fun writeText(name: String, text: String) {
        writeText(name) { it.write(text) }
    }

    /** Copies [text] in chunks; `Writer.append(CharSequence)` would first materialise a full String copy. */
    private fun java.io.Writer.writeChunked(text: StringBuilder) {
        val chunk = CharArray(8 * 1024)
        var start = 0
        while (start < text.length) {
            val end = minOf(start + chunk.size, text.length)
            text.getChars(start, end, chunk, 0)
            write(chunk, 0, end - start)
            start = end
        }
    }

    // M97: RFC 8216 §4.3.4.1 — an EXT-X-MEDIA audio entry without URI is muxed into the variant.
    internal fun selectMasterAudioRendition(
        master: HlsMultivariantPlaylist,
        variant: HlsVariant,
    ): HlsMediaRendition? {
        val audioGroup = master.audios.filter { it.groupId == variant.audioGroupId }
        val defaultAudioMuxedInVariant = audioGroup.any {
            it.url == null && (it.isDefault || audioGroup.none { g -> g.isDefault })
        }
        return if (defaultAudioMuxedInVariant) {
            null
        } else {
            audioGroup.filter { it.url != null }
                .sortedByDescending { if (it.isDefault) 1 else 0 }
                .firstOrNull()
        }
    }

    internal fun isLocalNetworkOutage(e: Throwable): Boolean {
        var cur: Throwable? = e
        var hops = 0
        while (cur != null && hops < 16) {
            if (cur is java.net.UnknownHostException ||
                cur is java.net.NoRouteToHostException ||
                (cur is java.net.ConnectException && cur.message.orEmpty().let { message ->
                    message.contains("unreachable", ignoreCase = true) ||
                        message.contains("ENETUNREACH", ignoreCase = true) ||
                        message.contains("ENETDOWN", ignoreCase = true)
                })
            ) {
                return true
            }
            cur = cur.cause
            hops++
        }
        return false
    }

    internal fun moveReplacing(src: File, dest: File) {
        val srcPath = src.toPath()
        val destPath = dest.toPath()
        var lastErr: java.nio.file.FileSystemException? = null
        for (attempt in 0..5) {
            try {
                try {
                    Files.move(srcPath, destPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(srcPath, destPath, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (e: java.nio.file.NoSuchFileException) {
                throw e
            } catch (e: java.nio.file.FileSystemException) {
                lastErr = e
                if (attempt < 5) {
                    try {
                        sleepFn(20L * (attempt + 1))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        throw lastErr ?: IOException("Failed to replace ${dest.name}")
    }

    private inline fun writeText(name: String, write: (java.io.Writer) -> Unit) {
        val tmp = File(activeDir, "playlist.tmp")
        tmp.bufferedWriter().use { write(it) }
        moveReplacing(tmp, File(activeDir, name))
    }

    companion object {
        private const val LOCAL_OUTAGE_GRACE_MS = 45_000L
        private const val SEGMENT_ATTEMPTS_BEFORE_SKIP = 3
        /** Per pass, so that a provider-wide outage is not answered with a request for every listed segment. */
        private const val MAX_LOOK_PAST_PROBES = 8
        private const val MIN_LAG_TOLERANCE_SEGMENTS = 3
        private const val ROLLBACK_CONFIRM_ADVANCES = 3
        private const val EARLY_END_LEAD_MS = 120_000L
        private val EARLY_END_REOPEN_DELAYS_MS = longArrayOf(5_000L, 15_000L, 30_000L)
        data class DvrFailoverTarget(
            val channel: ChannelEntity,
            val source: PlaylistSourceEntity?,
            val dnsIndex: Int,
            val isSamePrimarySource: Boolean,
        )

        fun buildOrderedDvrFailoverTargets(
            primaryChannel: ChannelEntity,
            primarySource: PlaylistSourceEntity?,
            primarySecrets: SourceSecrets,
            peers: List<Pair<ChannelEntity, PlaylistSourceEntity>>,
            secretsForSource: (String) -> SourceSecrets,
            primaryDnsIndex: Int = 0,
        ): List<DvrFailoverTarget> {
            val out = ArrayList<DvrFailoverTarget>(4 + peers.size * 2)
            if (primarySource?.sourceType == SourceType.XTREAM.name) {
                val primaryDnsCount = StreamUrlResolver.resolveXtreamBaseCandidates(primarySecrets).size.coerceAtLeast(1)
                for (dnsIdx in 0 until primaryDnsCount) {
                    if (dnsIdx != primaryDnsIndex) {
                        out.add(
                            DvrFailoverTarget(
                                channel = primaryChannel,
                                source = primarySource,
                                dnsIndex = dnsIdx,
                                isSamePrimarySource = true,
                            ),
                        )
                    }
                }
            }
            for ((peerCh, peerSrc) in peers) {
                if (peerSrc.sourceType == SourceType.JELLYFIN_LIVE.name) continue
                val peerDnsCount = if (peerSrc.sourceType == SourceType.XTREAM.name) {
                    StreamUrlResolver.resolveXtreamBaseCandidates(secretsForSource(peerSrc.id)).size.coerceAtLeast(1)
                } else {
                    1
                }
                for (dnsIdx in 0 until peerDnsCount) {
                    out.add(
                        DvrFailoverTarget(
                            channel = peerCh,
                            source = peerSrc,
                            dnsIndex = dnsIdx,
                            isSamePrimarySource = peerSrc.id == primarySource?.id,
                        ),
                    )
                }
            }
            return out
        }

        data class DvrFailoverSpec(
            val request: ResolvedPlaybackRequest,
            val sourceId: String?,
            val channelId: String,
        )

        /**
         * M110: Returns failover playback requests paired with their owning `sourceId` so callers
         * enforce backup-account connection quotas across ALL Xtream mirror DNS indices.
         */
        fun buildOrderedDvrFailoverSpecsWithSource(
            primaryChannel: ChannelEntity,
            primarySource: PlaylistSourceEntity?,
            primarySecrets: SourceSecrets,
            primaryUrl: String,
            peers: List<Pair<ChannelEntity, PlaylistSourceEntity>>,
            secretsForSource: (String) -> SourceSecrets,
            globalDefaultUserAgent: String,
            allowLoopbackStreams: Boolean = false,
            primaryDnsIndex: Int = 0,
        ): List<DvrFailoverSpec> {
            val targets = buildOrderedDvrFailoverTargets(
                primaryChannel = primaryChannel,
                primarySource = primarySource,
                primarySecrets = primarySecrets,
                peers = peers,
                secretsForSource = secretsForSource,
                primaryDnsIndex = primaryDnsIndex,
            )
            val seenUrls = HashSet<String>().apply {
                if (primaryUrl.isNotBlank()) add(primaryUrl)
            }
            val specs = ArrayList<DvrFailoverSpec>(targets.size)
            for (target in targets) {
                val targetSecrets = target.source?.let { secretsForSource(it.id) } ?: primarySecrets
                val req = StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
                    channel = target.channel,
                    source = target.source,
                    secrets = targetSecrets,
                    globalDefaultUserAgent = globalDefaultUserAgent,
                    backupDnsIndex = target.dnsIndex,
                )
                val normalized = if (allowLoopbackStreams && StreamUrlResolver.isLoopbackHttpUrl(req.url)) {
                    req.copy(allowPrivateLan = true)
                } else {
                    req
                }
                if (seenUrls.add(normalized.url)) {
                    specs.add(DvrFailoverSpec(request = normalized, sourceId = target.source?.id, channelId = target.channel.channelId))
                }
            }
            return specs
        }

        private val RETRYABLE_HTTP_CODES = setOf(408, 425, 429, 500, 502, 503, 504)
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val CHASE_FLUSH_BYTES = 128 * 1024
        private const val CHASE_FLUSH_INTERVAL_MS = 1_000L
        private const val RETAINED_SEGMENT_BYTES = 2 * 1024 * 1024
        private const val MAX_SAF_HLS_SEGMENT_BYTES = 16 * 1024 * 1024
        private const val MAX_RECONNECT_BACKOFF_MS = 5_000L
        /**
         * Default outage (no new media) tolerated on the last available feed before a recording gives up.
         * Unbounded: reconnect attempts (capped backoff) continue until the scheduled end, because [running]
         * already stops at `endMs` and a router/provider restart longer than any fixed budget must not
         * silently forfeit the rest of the recording window.
         */
        const val DEFAULT_RECONNECT_OUTAGE_BUDGET_MS = Long.MAX_VALUE
    }
}
