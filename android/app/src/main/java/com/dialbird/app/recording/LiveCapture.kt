package com.dialbird.app.recording

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.*
import com.dialbird.app.R
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AppLocaleContext
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
import kotlin.math.ceil

internal class CaptureError(
    message: String,
    val detailCode: String? = null,
) : IOException(message)
private class TemporaryResponse(val code: Int) : IOException("Provider returned HTTP $code.")
private class PartialExternalSegmentException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Decides when an in-progress (EVENT) HLS track playlist is rewritten. Rewriting the whole playlist after
 * every segment makes total flash I/O grow quadratically over long recordings, so non-final writes are
 * batched.
 *
 * The staleness bound must stay tight for chase-play: Media3's HLS playlist tracker raises a
 * PlaylistStuckException (fatal for the single-variant local playlist under the fail-fast policy) when an
 * EVENT playlist has not changed for 3.5 target durations. Writes only happen on capture polls (every
 * target/2) and the player re-reads an unchanged playlist every target/2, so the observed gap between
 * changes is about bound + 1 target duration. Bounding staleness at 1.5 target durations (capped at
 * [MAX_STALENESS_MS]) keeps that gap at ~2.5 target durations, a full target duration below the stuck limit.
 * Finalizing (stop, session rotation, end of capture) always writes, regardless of this policy.
 */
internal object PlaylistWriteThrottle {
    const val MAX_PENDING_SEGMENTS = 10
    const val MAX_STALENESS_MS = 6_000L
    /** Media3 DefaultHlsPlaylistTracker's default playlist-stuck coefficient (in target durations). */
    const val PLAYER_STUCK_TARGET_DURATIONS = 3.5

    /** Longest a pending segment may stay unpublished for a playlist with [targetDurationMs]. */
    fun stalenessBoundMs(targetDurationMs: Long): Long =
        if (targetDurationMs <= 0L) MAX_STALENESS_MS else minOf(MAX_STALENESS_MS, targetDurationMs * 3 / 2)

    /**
     * @param pendingSegments segments appended since the last playlist write.
     * @param writtenSegments segments contained in the last written playlist (0 = never written).
     * @param msSinceLastWrite monotonic milliseconds since the last write.
     * @param targetDurationMs the playlist's #EXT-X-TARGETDURATION in ms (<= 0 = unknown, uses [MAX_STALENESS_MS]).
     * @param forced true for structural changes (discontinuity, new init map, failover/reopen) that must land promptly.
     */
    fun shouldWrite(
        pendingSegments: Int,
        writtenSegments: Int,
        msSinceLastWrite: Long,
        targetDurationMs: Long,
        forced: Boolean = false,
    ): Boolean {
        if (pendingSegments <= 0) return false
        if (forced) return true
        // The first segment is always published so chase-play can start promptly.
        if (writtenSegments <= 0) return true
        if (pendingSegments >= MAX_PENDING_SEGMENTS) return true
        // A negative delta means the clock source is unreliable; prefer freshness over savings.
        return msSinceLastWrite < 0L || msSinceLastWrite >= stalenessBoundMs(targetDurationMs)
    }
}

internal object HlsPlaylistDurationPolicy {
    fun initialTargetDurationSec(targetDurationUs: Long): Int =
        if (targetDurationUs > 0L) ceil(targetDurationUs / 1_000_000.0).toInt().coerceAtLeast(1) else 1

    fun effectiveSegmentDurationSec(segmentDurationUs: Long): Int =
        if (segmentDurationUs > 0L) ceil(segmentDurationUs / 1_000_000.0).toInt().coerceAtLeast(1) else 1

    fun requiresPlaylistRotationForLargerTarget(
        publishedTargetDurationSec: Int,
        writtenSegments: Int,
        incomingDurationSec: Int,
    ): Boolean = writtenSegments > 0 && publishedTargetDurationSec > 0 && incomingDurationSec > publishedTargetDurationSec
}

/** One writer per recording. Files referenced by the offline playlists have already been fully written. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class LiveCapture(
    private val dir: File,
    private val request: ResolvedPlaybackRequest,
    private val endMs: Long,
    private val client: OkHttpClient = IptvHttpClient.sharedBaseClient,
    private val outputStreamFactory: (() -> OutputStream?)? = null,
    private val onStorageFallback: ((String) -> Unit)? = null,
    private val onBytesWritten: ((Long) -> Unit)? = null,
    private val context: Context? = null,
    private val backupRequestProvider: (() -> ResolvedPlaybackRequest?)? = null,
    private val onBackupFailover: ((Int) -> Unit)? = null,
    private val onAdMarkersUpdated: ((List<AdBreakMarker>) -> Unit)? = null,
) {
    private fun msg(@StringRes id: Int, fallback: String, vararg args: Any): String {
        val ctx = context ?: return fallback
        val wrapped = AppLocaleContext.wrap(ctx)
        return if (args.isEmpty()) wrapped.getString(id) else wrapped.getString(id, *args)
    }

    private var activeRequest: ResolvedPlaybackRequest = request
    private var origin: HttpUrl = request.url.toHttpUrlOrNull()
        ?: throw CaptureError(msg(R.string.recordings_capture_no_http, "The channel did not supply an HTTP stream."), RecordingDetailCodes.STREAM_ERROR)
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
    private val parser = HlsPlaylistParser()
    private val buffer = ByteArray(STREAM_BUFFER_BYTES)
    private val scte35Scanner = Scte35TsScanner(android.os.SystemClock.elapsedRealtime())
    private var lastReportedMarkerCount = 0

    private var safOutput: OutputStream? = null
    private var safAttempted = false
    private var safDisabled = false
    private var fallbackNotified = false
    private var totalBytesWritten = 0L

    private enum class HlsCaptureOutcome {
        ENDED,
        FAILED_OVER,
        REOPEN_ORIGIN,
    }

    private class PersistedTrackState {
        var count = 0
        var maxDuration = 1
        var lastDiscontinuity: Int? = null
        var lastMap: String? = null
        var lastCapturedUri: String? = null
        val mapFiles = mutableMapOf<Triple<String, Long, Long>, String>()
        val lines = StringBuilder()
        /** Number of segments present in the last playlist written to disk. */
        var writtenCount = 0
        var lastWriteElapsedMs = 0L
        /** A discontinuity / map change was appended but not yet written. */
        var structuralChangePending = false
    }
    private val persistedTrackStates = mutableMapOf<String, PersistedTrackState>()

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
        if (state.count <= 0) return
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
        state.lastWriteElapsedMs = android.os.SystemClock.elapsedRealtime()
        state.structuralChangePending = false
    }

    /** Writes the in-progress (EVENT) playlist when [PlaylistWriteThrottle] says the on-disk copy is due. */
    private fun maybeWriteTrackPlaylist(trackId: String, state: PersistedTrackState, forced: Boolean = false) {
        // Segments streamed to external (SAF) storage bump the count but have no playlist lines.
        if (state.lines.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (PlaylistWriteThrottle.shouldWrite(
                pendingSegments = state.count - state.writtenCount,
                writtenSegments = state.writtenCount,
                msSinceLastWrite = now - state.lastWriteElapsedMs,
                targetDurationMs = state.maxDuration * 1000L,
                forced = forced || state.structuralChangePending,
            )
        ) {
            writeTrackPlaylist(trackId, state, finalize = false)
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
            if (state.count > 0) {
                runCatching { writeTrackPlaylist(trackId, state, finalize = true) }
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
        val nextReq = runCatching { backupRequestProvider?.invoke() }.getOrNull() ?: return false
        val nextOrigin = nextReq.url.toHttpUrlOrNull() ?: return false
        // Publish any throttled tail before switching feeds; the old session may be finalized or appended to next.
        flushPendingPlaylists()
        activeRequest = nextReq
        origin = nextOrigin
        rotatedOnFailover = true
        scte35Scanner.onDiscontinuity(android.os.SystemClock.elapsedRealtime())
        failoverCount++
        onBackupFailover?.invoke(failoverCount)
        return true
    }

    private fun maybePublishAdMarkers(nowElapsedMs: Long) {
        val cb = onAdMarkersUpdated ?: return
        val snapshot = scte35Scanner.snapshotMarkers(nowElapsedMs)
        if (snapshot.size > lastReportedMarkerCount) {
            lastReportedMarkerCount = snapshot.size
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
        var failures = 0
        try {
            while (running()) {
                val openedAt = android.os.SystemClock.elapsedRealtime()
                try {
                    val entry = fetch(origin) { response ->
                        val body = response.body ?: throw CaptureError(msg(R.string.recordings_capture_no_media, "The channel sent no media."), RecordingDetailCodes.STREAM_ERROR)
                        val head = body.source().peek().use { it.readByteArray(7) }
                        if (head.toString(Charsets.US_ASCII) == "#EXTM3U" ||
                            response.header("Content-Type").orEmpty().contains("mpegurl", true) || origin.encodedPath.endsWith(".m3u8", true)) {
                            if (transport && !rotatedOnFailover) throw CaptureError(msg(R.string.recordings_capture_format_changed, "The provider changed the recording format."), RecordingDetailCodes.STREAM_ERROR)
                            transport = false
                            parsePlaylist(response)
                        } else {
                            val probe = body.source().peek()
                            if (!probe.request(377) || listOf(0L, 188L, 376L).any { probe.buffer[it].toInt() != 0x47 })
                                throw CaptureError(msg(R.string.recordings_capture_unsupported_stream, "This channel does not provide a recordable HLS or MPEG-TS stream."), RecordingDetailCodes.STREAM_ERROR)
                            transport = true
                            val extOut = acquireSafOutput()
                            if (extOut != null) {
                                activeSessionMode = "TS"
                                rotatedOnFailover = false
                                try {
                                    copy(body.byteStream(), extOut, checkInternalSpace = false)
                                } catch (sinkErr: StorageSinkException) {
                                    if (!running()) throw sinkErr
                                    closeSafOutput()
                                    safDisabled = true
                                    notifyFallback(msg(R.string.recordings_capture_external_fallback, "External storage was unavailable; saved to internal storage."))
                                    if (rotateSessionDirIfNeeded("TS")) partIndex = 0
                                    ensureInternalDir()
                                    val part = File(activeDir, if (partIndex == 0) "stream.ts" else "stream-$partIndex.ts")
                                    partIndex++
                                    BufferedOutputStream(part.outputStream(), STREAM_BUFFER_BYTES).use {
                                        copy(body.byteStream(), it, checkInternalSpace = true)
                                    }
                                }
                            } else {
                                if (rotateSessionDirIfNeeded("TS")) partIndex = 0
                                ensureInternalDir()
                                // A reconnect can restart timestamps or change tracks. Give each connection its own media item.
                                val part = File(activeDir, if (partIndex == 0) "stream.ts" else "stream-$partIndex.ts")
                                partIndex++
                                BufferedOutputStream(part.outputStream(), STREAM_BUFFER_BYTES).use {
                                    copy(body.byteStream(), it, checkInternalSpace = true)
                                }
                            }
                            null
                        }
                    }
                    if (entry != null) {
                        when (capturePlaylists(entry)) {
                            HlsCaptureOutcome.FAILED_OVER -> {
                                failures = 0
                                continue
                            }
                            HlsCaptureOutcome.REOPEN_ORIGIN -> {
                                flushPendingPlaylists()
                                missedSegments = true
                                backoff(failures++)
                                continue
                            }
                            HlsCaptureOutcome.ENDED -> break
                        }
                    }
                } catch (failure: IOException) {
                    if (!running()) break
                    val canFailover = failure !is StorageSinkException &&
                        (failure !is CaptureError ||
                            (failure.detailCode != RecordingDetailCodes.NO_SPACE &&
                                failure.detailCode != RecordingDetailCodes.PROTECTED_STREAM))
                    if (!transient(failure)) {
                        if (canFailover && trySwitchToBackupFeed()) {
                            failures = 0
                            continue
                        }
                        throw failure
                    }
                    if (failures >= 2 && canFailover && trySwitchToBackupFeed()) {
                        failures = 0
                        continue
                    }
                }
                if (!running()) break
                missedSegments = true
                if (android.os.SystemClock.elapsedRealtime() - openedAt >= 10_000) failures = 0
                if (failures >= 2 && trySwitchToBackupFeed()) {
                    failures = 0
                    continue
                }
                backoff(failures++)
            }
        } finally {
            finalizeActivePlaylists()
            val finalMarkers = scte35Scanner.finish(android.os.SystemClock.elapsedRealtime())
            if (finalMarkers.isNotEmpty()) {
                runCatching { onAdMarkersUpdated?.invoke(finalMarkers) }
            }
            closeSafOutput()
        }
        return if (missedSegments) msg(R.string.recordings_capture_part_unavailable, "Part of the live stream was unavailable.") else ""
    }

    private fun ensureInternalDir() {
        if (!activeDir.mkdirs() && !activeDir.isDirectory) {
            throw CaptureError(msg(R.string.recordings_capture_storage_unavailable, "Recording storage is unavailable."), RecordingDetailCodes.NO_SPACE)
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
        notifyFallback(msg(R.string.recordings_capture_external_fallback, "External storage was unavailable; saved to internal storage."))
        return null
    }

    private fun closeSafOutput() {
        val stream = safOutput ?: return
        safOutput = null
        runCatching { stream.flush() }
        runCatching { stream.close() }
    }

    private fun transient(e: IOException): Boolean {
        if (e is CaptureError || e is StorageSinkException) return false
        return generateSequence<Throwable>(e) { it.cause }.take(6).any {
            it is TemporaryResponse || it is java.io.InterruptedIOException || it is java.io.EOFException ||
                it is java.net.SocketException || it is java.net.ProtocolException || it is java.net.UnknownHostException
        }
    }

    private fun backoff(failures: Int) {
        val until = android.os.SystemClock.elapsedRealtime() + (500L shl failures.coerceIn(0, 5))
        while (running() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(100)
    }

    private inner class Track(
        val id: String,
        var playlist: HlsMediaPlaylist,
        val allowSafSingleTs: Boolean,
    ) {
        private val state = persistedTrackStates.getOrPut(id) { PersistedTrackState() }
        var next = playlist.mediaSequence + if (playlist.hasEndTag) 0 else (playlist.segments.size - 1).coerceAtLeast(0)
        // If resuming/failing over into an already-populated track, insert an HLS discontinuity before the next segment.
        var gap = state.count > 0
        var lastProgressMs = android.os.SystemClock.elapsedRealtime()
        var sequenceResetDetected = false
        var stalled = false
        var targetRotationNeeded = false
        val count: Int get() = state.count

        init {
            val upstreamTarget = HlsPlaylistDurationPolicy.initialTargetDurationSec(playlist.targetDurationUs)
            if (state.writtenCount == 0 && upstreamTarget > state.maxDuration) {
                state.maxDuration = upstreamTarget
            }
        }

        fun capture() {
            if (playlist.protectionSchemes != null) {
                throw CaptureError(msg(R.string.recordings_capture_stream_protected, "This provider protects the stream against recording."), RecordingDetailCodes.PROTECTED_STREAM)
            }
            val base = playlist.baseUri.toHttpUrlOrNull()
                ?: throw CaptureError(msg(R.string.recordings_capture_invalid_hls_location, "Invalid HLS playlist location."), RecordingDetailCodes.STREAM_ERROR)
            // Only treat a strictly backward media-sequence rollback as a sequence reset;
            // `mediaSequence + segments.size == next` simply means no new segment has published yet.
            if (!playlist.hasEndTag && playlist.segments.isNotEmpty() &&
                playlist.mediaSequence + playlist.segments.size < next
            ) {
                missedSegments = true
                gap = true
                sequenceResetDetected = true
                next = playlist.mediaSequence + (playlist.segments.size - 1).coerceAtLeast(0)
            }
            if (next < playlist.mediaSequence) { missedSegments = true; gap = true; next = playlist.mediaSequence }
            val lastUri = state.lastCapturedUri
            val skipUntilIdx = if (lastUri != null) {
                playlist.segments.indexOfFirst { seg -> base.resolve(seg.url)?.toString() == lastUri }
            } else {
                -1
            }
            val upstreamTargetSec = HlsPlaylistDurationPolicy.initialTargetDurationSec(playlist.targetDurationUs)
            if (HlsPlaylistDurationPolicy.requiresPlaylistRotationForLargerTarget(state.maxDuration, state.writtenCount, upstreamTargetSec)) {
                rotatedOnFailover = true
                targetRotationNeeded = true
                return
            }
            if (state.writtenCount == 0 && upstreamTargetSec > state.maxDuration) {
                state.maxDuration = upstreamTargetSec
            }
            for ((index, segment) in playlist.segments.withIndex()) {
                val seq = playlist.mediaSequence + index
                if ((skipUntilIdx >= 0 && index <= skipUntilIdx) || seq < next || !running()) {
                    next = maxOf(next, seq + 1)
                    continue
                }
                if (segment.hasGapTag) { missedSegments = true; gap = true; next = seq + 1; continue }
                requireClear(segment)
                if (allowSafSingleTs && !safDisabled && outputStreamFactory != null) {
                    if (segment.initializationSegment == null) {
                        val extOut = acquireSafOutput()
                        if (extOut != null) {
                            val url = base.resolve(segment.url)
                                ?: throw CaptureError(msg(R.string.recordings_capture_invalid_hls_segment, "Invalid HLS segment."), RecordingDetailCodes.STREAM_ERROR)
                            val wroteExternal = try {
                                saveSegmentToSaf(url, segment, extOut)
                                true
                            } catch (_: PartialExternalSegmentException) {
                                if (!running()) throw java.io.EOFException("Recording stopped")
                                missedSegments = true
                                gap = true
                                next = seq + 1
                                continue
                            } catch (sinkErr: StorageSinkException) {
                                if (!running()) throw sinkErr
                                closeSafOutput()
                                safDisabled = true
                                notifyFallback(msg(R.string.recordings_capture_external_fallback, "External storage was unavailable; saved to internal storage."))
                                false
                            }
                            if (wroteExternal) {
                                state.count++
                                state.lastCapturedUri = url.toString()
                                next = seq + 1
                                lastProgressMs = android.os.SystemClock.elapsedRealtime()
                                continue
                            }
                        }
                    } else if (safOutput != null) {
                        closeSafOutput()
                        safDisabled = true
                        notifyFallback(msg(R.string.recordings_capture_fragmented_hls_fallback, "Fragmented HLS stream saved to internal storage."))
                    } else {
                        safDisabled = true
                        notifyFallback(msg(R.string.recordings_capture_fragmented_hls_fallback, "Fragmented HLS stream saved to internal storage."))
                    }
                }
                ensureInternalDir()
                val map = segment.initializationSegment?.let { init ->
                    requireClear(init)
                    val url = base.resolve(init.url)
                        ?: throw CaptureError(msg(R.string.recordings_capture_invalid_hls_init, "Invalid HLS initialization segment."), RecordingDetailCodes.STREAM_ERROR)
                    state.mapFiles.getOrPut(Triple(url.toString(), init.byteRangeOffset, init.byteRangeLength)) {
                        "$id-init-${state.mapFiles.size}.mp4".also { saveSegment(url, init, it) }
                    }
                }
                val ext = if (map != null) "m4s" else "ts"
                val name = "$id-${state.count}.$ext"
                val url = base.resolve(segment.url)
                    ?: throw CaptureError(msg(R.string.recordings_capture_invalid_hls_segment, "Invalid HLS segment."), RecordingDetailCodes.STREAM_ERROR)
                saveSegment(url, segment, name)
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
                val roundedSegSec = HlsPlaylistDurationPolicy.effectiveSegmentDurationSec(segment.durationUs)
                if (HlsPlaylistDurationPolicy.requiresPlaylistRotationForLargerTarget(state.maxDuration, state.writtenCount, roundedSegSec)) {
                    // RFC 8216 §6.2.1: never increase #EXT-X-TARGETDURATION after a playlist is published; rotate first.
                    rotatedOnFailover = true
                    targetRotationNeeded = true
                    return
                }
                if (state.writtenCount == 0) {
                    state.maxDuration = maxOf(state.maxDuration, roundedSegSec)
                }
                state.lines.append(String.format(Locale.US, "#EXTINF:%.6f,\n%s\n", seconds, name))
                state.count++
                state.lastCapturedUri = url.toString()
                next = seq + 1
                lastProgressMs = android.os.SystemClock.elapsedRealtime()
                maybeWriteTrackPlaylist(id, state)
            }
            // Time-based flush even when this poll brought no new segment, so a throttled tail never
            // stays invisible to chase-play for longer than the staleness bound.
            maybeWriteTrackPlaylist(id, state)
            if (!playlist.hasEndTag && android.os.SystemClock.elapsedRealtime() - lastProgressMs >
                maxOf(45_000L, playlist.targetDurationUs / 1000 * 4)
            ) {
                missedSegments = true
                stalled = true
            }
        }
    }

    private fun capturePlaylists(entry: HlsPlaylist): HlsCaptureOutcome {
        val tracks = mutableListOf<Track>()
        if (entry is HlsMediaPlaylist) {
            rotateSessionDirIfNeeded("HLS_SINGLE")
            tracks += Track("index", entry, allowSafSingleTs = outputStreamFactory != null && !safDisabled)
        } else {
            val master = entry as? HlsMultivariantPlaylist
                ?: throw CaptureError(msg(R.string.recordings_capture_unsupported_hls, "Unsupported HLS playlist."), RecordingDetailCodes.STREAM_ERROR)
            val variant = master.variants.filter { it.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
                .maxByOrNull { it.format.bitrate }
                ?: throw CaptureError(msg(R.string.recordings_capture_no_hls_variant, "No playable HLS variant."), RecordingDetailCodes.STREAM_ERROR)
            val audio = master.audios.filter { it.groupId == variant.audioGroupId && it.url != null }
                .sortedByDescending { it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT }.firstOrNull()
            val singleTrack = audio == null
            if (!singleTrack && (outputStreamFactory != null || safOutput != null)) {
                closeSafOutput()
                safDisabled = true
                notifyFallback(msg(R.string.recordings_capture_multitrack_hls_fallback, "Multi-track HLS stream saved to internal storage."))
            }
            rotateSessionDirIfNeeded(if (singleTrack) "HLS_SINGLE" else "HLS_DUAL")
            tracks += Track(if (singleTrack) "index" else "video", media(variant.url.toString()), allowSafSingleTs = singleTrack && outputStreamFactory != null && !safDisabled)
            if (audio != null) tracks += Track("audio", media(audio.url.toString()), allowSafSingleTs = false)
        }
        var failures = 0
        var firstPass = true
        var pendingFailure = false
        val originStr = origin.toString()
        while (running()) {
            pendingFailure = false
            for (track in tracks) {
                try {
                    if (!firstPass && !track.playlist.hasEndTag) track.playlist = media(track.playlist.baseUri)
                    track.capture()
                    if (track.sequenceResetDetected || track.stalled || track.targetRotationNeeded) {
                        track.sequenceResetDetected = false
                        track.stalled = false
                        track.targetRotationNeeded = false
                        return HlsCaptureOutcome.REOPEN_ORIGIN
                    }
                } catch (e: IOException) {
                    if (!running()) break
                    val derivedTrackUrl = track.playlist.baseUri != originStr
                    val protectedOrNoSpace = e is CaptureError &&
                        (e.detailCode == RecordingDetailCodes.NO_SPACE || e.detailCode == RecordingDetailCodes.PROTECTED_STREAM)
                    if (!transient(e) && !derivedTrackUrl) {
                        val canFailover = e !is StorageSinkException && !protectedOrNoSpace
                        if (canFailover && trySwitchToBackupFeed()) {
                            return HlsCaptureOutcome.FAILED_OVER
                        }
                        throw e
                    }
                    if (!transient(e) && derivedTrackUrl && !protectedOrNoSpace && e !is StorageSinkException) {
                        return if (trySwitchToBackupFeed()) HlsCaptureOutcome.FAILED_OVER else HlsCaptureOutcome.REOPEN_ORIGIN
                    }
                    pendingFailure = true
                }
            }
            firstPass = false
            if (tracks.size == 2 && tracks.all { it.count > 0 } && !File(activeDir, "index.m3u8").isFile) {
                ensureInternalDir()
                writeText("index.m3u8", "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"a\"\nvideo.m3u8\n")
            }
            if (pendingFailure) {
                if (failures >= 2) {
                    return if (trySwitchToBackupFeed()) HlsCaptureOutcome.FAILED_OVER else HlsCaptureOutcome.REOPEN_ORIGIN
                }
                backoff(failures++)
                continue
            }
            failures = 0
            if (tracks.all { it.playlist.hasEndTag }) {
                if (System.currentTimeMillis() + 3000L < endMs) {
                    missedSegments = true
                    return HlsCaptureOutcome.REOPEN_ORIGIN
                }
                return HlsCaptureOutcome.ENDED
            }
            val poll = (tracks.minOf { it.playlist.targetDurationUs } / 2000L).coerceIn(500L, 5000L)
            val until = android.os.SystemClock.elapsedRealtime() + poll
            while (running() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(150)
        }
        if (pendingFailure) missedSegments = true
        return HlsCaptureOutcome.ENDED
    }

    private fun requireClear(segment: HlsMediaPlaylist.SegmentBase) {
        if (segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null)
            throw CaptureError(msg(R.string.recordings_capture_encrypted_hls, "Encrypted HLS streams are unavailable for recording."), RecordingDetailCodes.PROTECTED_STREAM)
    }

    private fun media(url: String): HlsMediaPlaylist = fetch(url.toHttpUrlOrNull()
        ?: throw CaptureError(msg(R.string.recordings_capture_invalid_playlist_url, "Invalid playlist URL."), RecordingDetailCodes.STREAM_ERROR)) { response ->
            parsePlaylist(response) as? HlsMediaPlaylist
                ?: throw CaptureError(msg(R.string.recordings_capture_expected_media_playlist, "Expected an HLS media playlist."), RecordingDetailCodes.STREAM_ERROR)
        }

    private fun parsePlaylist(response: Response): HlsPlaylist {
        val source = response.body?.source() ?: throw CaptureError(msg(R.string.recordings_capture_empty_playlist, "Empty playlist."), RecordingDetailCodes.STREAM_ERROR)
        if (source.request(4L * 1024 * 1024 + 1)) throw CaptureError(msg(R.string.recordings_capture_playlist_too_large, "The HLS playlist is too large."), RecordingDetailCodes.STREAM_ERROR)
        return parser.parse(Uri.parse(response.request.url.toString()), source.inputStream())
    }

    private fun running() = !stopped && System.currentTimeMillis() < endMs
    private fun checkSpace() {
        if (activeDir.usableSpace < 64L * 1024 * 1024) {
            throw CaptureError(msg(R.string.recordings_capture_low_storage, "Recording stopped because device storage is low."), RecordingDetailCodes.NO_SPACE)
        }
    }

    private inline fun <T> fetch(url: HttpUrl, range: String? = null, read: (Response) -> T): T {
        if (!running()) throw IOException("Recording stopped")
        val builder = Request.Builder().url(url).header("User-Agent", activeRequest.userAgent)
            .tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(
                    allowPrivateLan = activeRequest.allowPrivateLan,
                    rootOriginHost = origin.host,
                ),
            )
        if (url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port)
            activeRequest.headers.forEach { (k, v) -> builder.header(k, v) }
        if (range != null) builder.header("Range", range)
        val call = client.newCall(builder.build())
        active.set(call)
        try {
            if (!running()) throw IOException("Recording stopped")
            return call.execute().use { response ->
                if (response.code in RETRYABLE_HTTP_CODES ||
                    ((response.code == 404 || response.code == 410) && url != origin)) throw TemporaryResponse(response.code)
                if (!response.isSuccessful) throw CaptureError(msg(R.string.recordings_capture_http_error, "Provider returned HTTP ${response.code}.", response.code), RecordingDetailCodes.STREAM_ERROR)
                if (range != null && response.code != 206) throw CaptureError(msg(R.string.recordings_capture_byte_range_error, "Provider did not honor a segment byte range."), RecordingDetailCodes.STREAM_ERROR)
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
        var lastFlushMs = android.os.SystemClock.elapsedRealtime()
        spillFile.inputStream().use { fis ->
            while (running()) {
                val n = fis.read(buffer)
                if (n < 0) break
                extOut.write(buffer, 0, n)
                committed += n
                sinceFlush += n
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                scte35Scanner.feed(buffer, 0, n, nowElapsed)
                if (sinceFlush >= CHASE_FLUSH_BYTES || nowElapsed - lastFlushMs >= CHASE_FLUSH_INTERVAL_MS) {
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
            maybePublishAdMarkers(android.os.SystemClock.elapsedRealtime())
        }
        return committed
    }

    private fun saveSegmentToSaf(url: HttpUrl, segment: HlsMediaPlaylist.SegmentBase, extOut: OutputStream) {
        val length = segment.byteRangeLength
        val range = if (length == C.LENGTH_UNSET.toLong()) null else "bytes=${segment.byteRangeOffset}-${segment.byteRangeOffset + length - 1}"
        fetch(url, range) { response ->
            val body = response.body ?: throw CaptureError(msg(R.string.recordings_capture_empty_segment, "Empty media segment."), RecordingDetailCodes.STREAM_ERROR)
            val expected = if (range != null) length else body.contentLength()
            val input = body.byteStream()

            // Stage >16 MiB segments to a temporary local spill file when disk headroom permits so
            // incomplete downloads never leak partial prefixes into external/NAS TS output.
            val extTmp = File(sessionRoot, "ext-seg.tmp")
            var spillOut: BufferedOutputStream? = null
            var spilledToDisk = false
            var directTsMode = false
            var directCommitted = 0L
            val tsCarry = ByteArray(188)
            var tsCarryLen = 0
            val initialCap = if (expected in 1..MAX_SAF_HLS_SEGMENT_BYTES) expected.toInt() else STREAM_BUFFER_BYTES
            val staged = if (expected > MAX_SAF_HLS_SEGMENT_BYTES) null else ByteArrayOutputStream(initialCap)
            var written = 0L

            fun emitTsAlignedDirect(src: ByteArray, off: Int, len: Int) {
                var pos = off
                var rem = len
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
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
                        tsCarryLen = 0
                    }
                }
                val alignedLen = rem - (rem % 188)
                if (alignedLen > 0) {
                    extOut.write(src, pos, alignedLen)
                    scte35Scanner.feed(src, pos, alignedLen, nowElapsed)
                    directCommitted += alignedLen.toLong()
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
                        written += n
                        when {
                            spilledToDisk -> {
                                spillOut!!.write(buffer, 0, n)
                            }
                            directTsMode -> {
                                emitTsAlignedDirect(buffer, 0, n)
                                if (directCommitted % CHASE_FLUSH_BYTES < n) {
                                    extOut.flush()
                                }
                            }
                            staged != null && staged.size() + n <= MAX_SAF_HLS_SEGMENT_BYTES -> {
                                staged.write(buffer, 0, n)
                            }
                            else -> {
                                val bufferedBytes = staged?.toByteArray() ?: ByteArray(0)
                                staged?.reset()
                                if (canSpillExternalSegmentToDisk(maxOf(expected, written))) {
                                    spillOut = BufferedOutputStream(extTmp.outputStream(), STREAM_BUFFER_BYTES)
                                    if (bufferedBytes.isNotEmpty()) spillOut!!.write(bufferedBytes)
                                    spillOut!!.write(buffer, 0, n)
                                    spilledToDisk = true
                                } else {
                                    directTsMode = true
                                    if (bufferedBytes.isNotEmpty()) emitTsAlignedDirect(bufferedBytes, 0, bufferedBytes.size)
                                    emitTsAlignedDirect(buffer, 0, n)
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

                val complete = written > 0L && (expected < 0L || written == expected) && running()
                if (!complete) {
                    if (directTsMode && directCommitted > 0L) {
                        runCatching { extOut.flush() }
                        totalBytesWritten += directCommitted
                        onBytesWritten?.invoke(totalBytesWritten)
                        throw PartialExternalSegmentException("External HLS segment truncated after $directCommitted bytes")
                    }
                    throw java.io.EOFException("Incomplete segment")
                }

                when {
                    spilledToDisk -> {
                        val committed = copyDiskSpillToExternal(extTmp, extOut)
                        if (committed != written) {
                            throw PartialExternalSegmentException("Interrupted while committing staged HLS segment")
                        }
                    }
                    directTsMode -> {
                        // Discard any trailing sub-188-byte incomplete TS packet rather than corrupting alignment.
                        tsCarryLen = 0
                        extOut.flush()
                        totalBytesWritten += directCommitted
                        onBytesWritten?.invoke(totalBytesWritten)
                        maybePublishAdMarkers(android.os.SystemClock.elapsedRealtime())
                    }
                    else -> {
                        val payload = staged?.toByteArray() ?: ByteArray(0)
                        if (payload.isNotEmpty()) {
                            extOut.write(payload)
                            val nowElapsed = android.os.SystemClock.elapsedRealtime()
                            scte35Scanner.feed(payload, 0, payload.size, nowElapsed)
                            extOut.flush()
                            totalBytesWritten += payload.size.toLong()
                            onBytesWritten?.invoke(totalBytesWritten)
                            maybePublishAdMarkers(nowElapsed)
                        }
                    }
                }
            } finally {
                runCatching { spillOut?.close() }
                if (extTmp.exists()) runCatching { extTmp.delete() }
            }
        }
    }

    private fun saveSegment(url: HttpUrl, segment: HlsMediaPlaylist.SegmentBase, name: String) {
        val length = segment.byteRangeLength
        val range = if (length == C.LENGTH_UNSET.toLong()) null else "bytes=${segment.byteRangeOffset}-${segment.byteRangeOffset + length - 1}"
        val tmp = File(activeDir, "segment.tmp")
        try {
            val expected = fetch(url, range) { response ->
                val body = response.body ?: throw CaptureError(msg(R.string.recordings_capture_empty_segment, "Empty media segment."), RecordingDetailCodes.STREAM_ERROR)
                BufferedOutputStream(tmp.outputStream(), STREAM_BUFFER_BYTES).use {
                    copy(body.byteStream(), it, checkInternalSpace = true, reportProgress = false)
                }
                if (range != null) length else body.contentLength()
            }
            if (tmp.length() == 0L || (expected >= 0 && tmp.length() != expected) || !running()) throw java.io.EOFException("Incomplete segment")
            val segLen = tmp.length()
            Files.move(tmp.toPath(), File(activeDir, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            totalBytesWritten += segLen
            onBytesWritten?.invoke(totalBytesWritten)
        } finally { tmp.delete() }
    }

    private fun copy(
        input: InputStream,
        output: OutputStream,
        checkInternalSpace: Boolean = true,
        reportProgress: Boolean = true,
    ): Long {
        var sinceCheck = 0
        var sinceFlush = 0
        var lastFlushMs = android.os.SystemClock.elapsedRealtime()
        var written = 0L
        if (checkInternalSpace) checkSpace()
        while (running()) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            written += n
            sinceCheck += n
            sinceFlush += n
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            scte35Scanner.feed(buffer, 0, n, nowElapsed)
            if (sinceFlush >= CHASE_FLUSH_BYTES || nowElapsed - lastFlushMs >= CHASE_FLUSH_INTERVAL_MS) {
                output.flush()
                if (reportProgress) {
                    totalBytesWritten += sinceFlush
                    onBytesWritten?.invoke(totalBytesWritten)
                    maybePublishAdMarkers(nowElapsed)
                }
                sinceFlush = 0
                lastFlushMs = nowElapsed
            }
            if (checkInternalSpace && sinceCheck >= 1024 * 1024) {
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

    private inline fun writeText(name: String, write: (java.io.Writer) -> Unit) {
        val tmp = File(activeDir, "playlist.tmp")
        tmp.bufferedWriter().use { write(it) }
        try {
            Files.move(tmp.toPath(), File(activeDir, name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), File(activeDir, name).toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private val RETRYABLE_HTTP_CODES = setOf(408, 425, 429, 500, 502, 503, 504)
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val CHASE_FLUSH_BYTES = 128 * 1024
        private const val CHASE_FLUSH_INTERVAL_MS = 1_000L
        private const val MAX_SAF_HLS_SEGMENT_BYTES = 16 * 1024 * 1024
    }
}
