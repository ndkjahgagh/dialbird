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
    private val active = AtomicReference<Call?>()
    @Volatile private var stopped = false
    private var missedSegments = false
    private var failoverCount = 0
    private val parser = HlsPlaylistParser()
    private val buffer = ByteArray(STREAM_BUFFER_BYTES)
    private val scte35Scanner = Scte35TsScanner(android.os.SystemClock.elapsedRealtime())
    private var lastReportedMarkerCount = 0

    private var safOutput: BufferedOutputStream? = null
    private var safAttempted = false
    private var safDisabled = false
    private var fallbackNotified = false
    private var totalBytesWritten = 0L

    private fun trySwitchToBackupFeed(): Boolean {
        val nextReq = runCatching { backupRequestProvider?.invoke() }.getOrNull() ?: return false
        val nextOrigin = nextReq.url.toHttpUrlOrNull() ?: return false
        activeRequest = nextReq
        origin = nextOrigin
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
                            if (transport) throw CaptureError(msg(R.string.recordings_capture_format_changed, "The provider changed the recording format."), RecordingDetailCodes.STREAM_ERROR)
                            parsePlaylist(response)
                        } else {
                            val probe = body.source().peek()
                            if (!probe.request(377) || listOf(0L, 188L, 376L).any { probe.buffer[it].toInt() != 0x47 })
                                throw CaptureError(msg(R.string.recordings_capture_unsupported_stream, "This channel does not provide a recordable HLS or MPEG-TS stream."), RecordingDetailCodes.STREAM_ERROR)
                            transport = true
                            val extOut = acquireSafOutput()
                            if (extOut != null) {
                                copy(body.byteStream(), extOut, checkInternalSpace = false)
                            } else {
                                ensureInternalDir()
                                // A reconnect can restart timestamps or change tracks. Give each connection its own media item.
                                val part = File(dir, if (partIndex == 0) "stream.ts" else "stream-$partIndex.ts")
                                partIndex++
                                BufferedOutputStream(part.outputStream(), STREAM_BUFFER_BYTES).use {
                                    copy(body.byteStream(), it, checkInternalSpace = true)
                                }
                            }
                            null
                        }
                    }
                    if (entry != null) {
                        val hlsFailedOver = capturePlaylists(entry)
                        if (hlsFailedOver && running()) {
                            failures = 0
                            continue
                        }
                        break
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
            val finalMarkers = scte35Scanner.finish(android.os.SystemClock.elapsedRealtime())
            if (finalMarkers.isNotEmpty()) {
                runCatching { onAdMarkersUpdated?.invoke(finalMarkers) }
            }
            closeSafOutput()
        }
        return if (missedSegments) msg(R.string.recordings_capture_part_unavailable, "Part of the live stream was unavailable.") else ""
    }

    private fun ensureInternalDir() {
        if (!dir.mkdirs() && !dir.isDirectory) {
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

    private fun acquireSafOutput(): BufferedOutputStream? {
        if (safDisabled || outputStreamFactory == null) return null
        safOutput?.let { return it }
        if (safAttempted) return null
        safAttempted = true
        val opened = runCatching { outputStreamFactory?.invoke() }.getOrNull()
        if (opened != null) {
            val buffered = BufferedOutputStream(opened, STREAM_BUFFER_BYTES)
            safOutput = buffered
            return buffered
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
        var next = playlist.mediaSequence + if (playlist.hasEndTag) 0 else (playlist.segments.size - 1).coerceAtLeast(0)
        var lastDiscontinuity: Int? = null
        var lastMap: String? = null
        var count = 0
        var maxDuration = 1
        var gap = false
        var lastProgressMs = android.os.SystemClock.elapsedRealtime()
        val mapFiles = mutableMapOf<Triple<String, Long, Long>, String>()
        val lines = StringBuilder()

        fun capture() {
            if (playlist.protectionSchemes != null) {
                throw CaptureError(msg(R.string.recordings_capture_stream_protected, "This provider protects the stream against recording."), RecordingDetailCodes.PROTECTED_STREAM)
            }
            if (next < playlist.mediaSequence) { missedSegments = true; gap = true; next = playlist.mediaSequence }
            val base = playlist.baseUri.toHttpUrlOrNull()
                ?: throw CaptureError(msg(R.string.recordings_capture_invalid_hls_location, "Invalid HLS playlist location."), RecordingDetailCodes.STREAM_ERROR)
            for ((index, segment) in playlist.segments.withIndex()) {
                val seq = playlist.mediaSequence + index
                if (seq < next || !running()) continue
                if (segment.hasGapTag) { missedSegments = true; gap = true; next = seq + 1; continue }
                requireClear(segment)
                if (allowSafSingleTs && !safDisabled && outputStreamFactory != null) {
                    if (segment.initializationSegment == null) {
                        val extOut = acquireSafOutput()
                        if (extOut != null) {
                            val url = base.resolve(segment.url)
                                ?: throw CaptureError(msg(R.string.recordings_capture_invalid_hls_segment, "Invalid HLS segment."), RecordingDetailCodes.STREAM_ERROR)
                            saveSegmentToSaf(url, segment, extOut)
                            count++
                            next = seq + 1
                            lastProgressMs = android.os.SystemClock.elapsedRealtime()
                            continue
                        }
                    } else if (safOutput != null) {
                        throw CaptureError(msg(R.string.recordings_capture_format_changed, "The provider changed the recording format."), RecordingDetailCodes.STREAM_ERROR)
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
                    mapFiles.getOrPut(Triple(url.toString(), init.byteRangeOffset, init.byteRangeLength)) {
                        "$id-init-${mapFiles.size}.mp4".also { saveSegment(url, init, it) }
                    }
                }
                val ext = if (map != null) "m4s" else "ts"
                val name = "$id-$count.$ext"
                val url = base.resolve(segment.url)
                    ?: throw CaptureError(msg(R.string.recordings_capture_invalid_hls_segment, "Invalid HLS segment."), RecordingDetailCodes.STREAM_ERROR)
                saveSegment(url, segment, name)
                val discontinuity = playlist.discontinuitySequence + segment.relativeDiscontinuitySequence
                if (lastDiscontinuity != null && (gap || lastDiscontinuity != discontinuity)) lines.append("#EXT-X-DISCONTINUITY\n")
                gap = false
                lastDiscontinuity = discontinuity
                if (map != lastMap && map != null) lines.append("#EXT-X-MAP:URI=\"$map\"\n")
                lastMap = map
                val seconds = segment.durationUs / 1_000_000.0
                maxDuration = maxOf(maxDuration, ceil(seconds).toInt())
                lines.append(String.format(Locale.US, "#EXTINF:%.6f,\n%s\n", seconds, name))
                count++
                next = seq + 1
                lastProgressMs = android.os.SystemClock.elapsedRealtime()
                writeText("$id.m3u8", "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:$maxDuration\n" +
                    "#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MEDIA-SEQUENCE:0\n" + lines + "#EXT-X-ENDLIST\n")
            }
            if (!playlist.hasEndTag && android.os.SystemClock.elapsedRealtime() - lastProgressMs >
                maxOf(45_000L, playlist.targetDurationUs / 1000 * 4)) missedSegments = true
        }
    }

    private fun capturePlaylists(entry: HlsPlaylist): Boolean {
        val tracks = mutableListOf<Track>()
        if (entry is HlsMediaPlaylist) {
            tracks += Track("index", entry, allowSafSingleTs = outputStreamFactory != null)
        } else {
            val master = entry as? HlsMultivariantPlaylist
                ?: throw CaptureError(msg(R.string.recordings_capture_unsupported_hls, "Unsupported HLS playlist."), RecordingDetailCodes.STREAM_ERROR)
            val variant = master.variants.filter { it.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
                .maxByOrNull { it.format.bitrate }
                ?: throw CaptureError(msg(R.string.recordings_capture_no_hls_variant, "No playable HLS variant."), RecordingDetailCodes.STREAM_ERROR)
            val audio = master.audios.filter { it.groupId == variant.audioGroupId && it.url != null }
                .sortedByDescending { it.format.selectionFlags and C.SELECTION_FLAG_DEFAULT }.firstOrNull()
            val singleTrack = audio == null
            if (!singleTrack && outputStreamFactory != null) {
                safDisabled = true
                notifyFallback(msg(R.string.recordings_capture_multitrack_hls_fallback, "Multi-track HLS stream saved to internal storage."))
            }
            tracks += Track(if (singleTrack) "index" else "video", media(variant.url.toString()), allowSafSingleTs = singleTrack && outputStreamFactory != null)
            if (audio != null) tracks += Track("audio", media(audio.url.toString()), allowSafSingleTs = false)
        }
        var failures = 0
        var firstPass = true
        var pendingFailure = false
        while (running()) {
            pendingFailure = false
            for (track in tracks) {
                try {
                    if (!firstPass && !track.playlist.hasEndTag) track.playlist = media(track.playlist.baseUri)
                    track.capture()
                } catch (e: IOException) {
                    if (!running()) break
                    if (!transient(e)) {
                        val canFailover = e !is StorageSinkException &&
                            (e !is CaptureError ||
                                (e.detailCode != RecordingDetailCodes.NO_SPACE &&
                                    e.detailCode != RecordingDetailCodes.PROTECTED_STREAM))
                        if (canFailover && trySwitchToBackupFeed()) {
                            return true
                        }
                        throw e
                    }
                    pendingFailure = true
                }
            }
            firstPass = false
            if (tracks.size == 2 && tracks.all { it.count > 0 } && !File(dir, "index.m3u8").isFile) {
                ensureInternalDir()
                writeText("index.m3u8", "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO=\"a\"\nvideo.m3u8\n")
            }
            if (pendingFailure) {
                if (failures >= 2 && trySwitchToBackupFeed()) {
                    return true
                }
                backoff(failures++)
                continue
            }
            failures = 0
            if (tracks.all { it.playlist.hasEndTag }) {
                if (System.currentTimeMillis() + 3000 < endMs) missedSegments = true
                break
            }
            val poll = (tracks.minOf { it.playlist.targetDurationUs } / 2000L).coerceIn(500L, 5000L)
            val until = android.os.SystemClock.elapsedRealtime() + poll
            while (running() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(150)
        }
        if (pendingFailure) missedSegments = true
        return false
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
        if (dir.usableSpace < 64L * 1024 * 1024) {
            throw CaptureError(msg(R.string.recordings_capture_low_storage, "Recording stopped because device storage is low."), RecordingDetailCodes.NO_SPACE)
        }
    }

    private inline fun <T> fetch(url: HttpUrl, range: String? = null, read: (Response) -> T): T {
        if (!running()) throw IOException("Recording stopped")
        val builder = Request.Builder().url(url).header("User-Agent", activeRequest.userAgent)
        if (url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port)
            activeRequest.headers.forEach { (k, v) -> builder.header(k, v) }
        if (range != null) builder.header("Range", range)
        val call = client.newCall(builder.build())
        active.set(call)
        try {
            if (!running()) throw IOException("Recording stopped")
            return call.execute().use { response ->
                if (response.code in setOf(408, 425, 429, 500, 502, 503, 504) ||
                    ((response.code == 404 || response.code == 410) && url != origin)) throw TemporaryResponse(response.code)
                if (!response.isSuccessful) throw CaptureError(msg(R.string.recordings_capture_http_error, "Provider returned HTTP ${response.code}.", response.code), RecordingDetailCodes.STREAM_ERROR)
                if (range != null && response.code != 206) throw CaptureError(msg(R.string.recordings_capture_byte_range_error, "Provider did not honor a segment byte range."), RecordingDetailCodes.STREAM_ERROR)
                read(response)
            }
        } finally { active.compareAndSet(call, null) }
    }

    private fun saveSegmentToSaf(url: HttpUrl, segment: HlsMediaPlaylist.SegmentBase, extOut: BufferedOutputStream) {
        val length = segment.byteRangeLength
        val range = if (length == C.LENGTH_UNSET.toLong()) null else "bytes=${segment.byteRangeOffset}-${segment.byteRangeOffset + length - 1}"
        fetch(url, range) { response ->
            val body = response.body ?: throw CaptureError(msg(R.string.recordings_capture_empty_segment, "Empty media segment."), RecordingDetailCodes.STREAM_ERROR)
            val expected = if (range != null) length else body.contentLength()
            if (expected > MAX_SAF_HLS_SEGMENT_BYTES) {
                val written = copy(body.byteStream(), extOut, checkInternalSpace = false)
                if (written == 0L || (expected >= 0 && written != expected) || !running()) {
                    throw java.io.EOFException("Incomplete segment")
                }
                return@fetch
            }
            val initialCap = if (expected in 1..MAX_SAF_HLS_SEGMENT_BYTES) expected.toInt() else STREAM_BUFFER_BYTES
            val staged = ByteArrayOutputStream(initialCap)
            val input = body.byteStream()
            var streamedDirectly = false
            var written = 0L
            while (running()) {
                val n = input.read(buffer)
                if (n < 0) break
                val nowElapsed = android.os.SystemClock.elapsedRealtime()
                scte35Scanner.feed(buffer, 0, n, nowElapsed)
                written += n
                if (!streamedDirectly && staged.size() + n <= MAX_SAF_HLS_SEGMENT_BYTES) {
                    staged.write(buffer, 0, n)
                } else {
                    if (!streamedDirectly) {
                        staged.writeTo(extOut)
                        staged.reset()
                        streamedDirectly = true
                    }
                    extOut.write(buffer, 0, n)
                    if (written % CHASE_FLUSH_BYTES < n) {
                        extOut.flush()
                    }
                }
            }
            if (written == 0L || (expected >= 0 && written != expected) || !running()) {
                throw java.io.EOFException("Incomplete segment")
            }
            if (!streamedDirectly) {
                staged.writeTo(extOut)
            }
            extOut.flush()
            totalBytesWritten += written
            onBytesWritten?.invoke(totalBytesWritten)
        }
    }

    private fun saveSegment(url: HttpUrl, segment: HlsMediaPlaylist.SegmentBase, name: String) {
        val length = segment.byteRangeLength
        val range = if (length == C.LENGTH_UNSET.toLong()) null else "bytes=${segment.byteRangeOffset}-${segment.byteRangeOffset + length - 1}"
        val tmp = File(dir, "segment.tmp")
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
            Files.move(tmp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE)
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
        val tmp = File(dir, "playlist.tmp")
        tmp.writeText(text)
        Files.move(tmp.toPath(), File(dir, name).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val CHASE_FLUSH_BYTES = 128 * 1024
        private const val CHASE_FLUSH_INTERVAL_MS = 1_000L
        private const val MAX_SAF_HLS_SEGMENT_BYTES = 16 * 1024 * 1024
    }
}
