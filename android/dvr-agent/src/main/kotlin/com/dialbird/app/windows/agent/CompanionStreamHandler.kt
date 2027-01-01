package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal data class NasLeadCacheKey(
    val recordingId: String,
    val status: String,
    val smbRelativePath: String,
    val smbTargetId: String?,
    val activeTargetId: String?,
)

internal data class NasLeadCacheEntry(
    val result: WindowsRecordingStorage.LeadingNasPartResult,
    val cachedAtMs: Long,
)

/** Abstraction over an open SMB read handle for [CompanionStreamHandler] testing and streaming (D04). */
interface CompanionSmbReadSession : Closeable {
    val fileLength: Long
    fun read(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int
}

internal fun invalidateSharedNasLeadCache(
    cache: ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry>,
    recordingId: String? = null,
) {
    if (recordingId == null) {
        cache.clear()
    } else {
        cache.keys.removeIf { it.recordingId == recordingId }
    }
}

/**
 * Unified leading-NAS probe cache shared by [CompanionScheduleHandler] and [CompanionStreamHandler] (D04).
 *
 * Caches [WindowsRecordingStorage.LeadingNasPartResult.Present] and confirmed
 * [WindowsRecordingStorage.LeadingNasPartResult.Absent] up to [ttlMs], and **NEVER** caches
 * [WindowsRecordingStorage.LeadingNasPartResult.Unreachable] (also evicting any stale cached entry for
 * the key so NAS reconnection takes effect immediately).
 */
internal fun probeLeadingNasCached(
    cache: ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry>,
    rec: Recording,
    localFiles: List<File>,
    smbConfig: SmbDvrConfig,
    nowMsProvider: () -> Long,
    ttlMs: Long,
    maxEntries: Int,
    probe: (SmbDvrConfig, String) -> SmbSizeResult,
): WindowsRecordingStorage.LeadingNasPartResult {
    val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() } ?: return WindowsRecordingStorage.LeadingNasPartResult.Absent
    val key = NasLeadCacheKey(
        recordingId = rec.id,
        status = rec.status,
        smbRelativePath = rel,
        smbTargetId = rec.smbTargetId,
        activeTargetId = if (smbConfig.isConfigured) SmbRecordingStorage.computeTargetId(smbConfig) else null,
    )
    val now = nowMsProvider()
    cache[key]?.let { cached ->
        if (now - cached.cachedAtMs in 0L until ttlMs) {
            return cached.result
        }
    }
    val probed = WindowsRecordingStorage.probeLeadingNasPart(
        recording = rec,
        localParts = localFiles,
        smbConfig = smbConfig,
        probe = probe,
    )
    if (probed is WindowsRecordingStorage.LeadingNasPartResult.Unreachable && probed.unavailableReason == null) {
        // D04: Never cache transient Unreachable outages for 60s; evict any stale Present entry so recovery is immediate.
        // Deterministic config states (unconfigured / share mismatch) are safe to cache because NasLeadCacheKey
        // includes both smbTargetId and configured activeTargetId.
        cache.remove(key)
        return probed
    }
    if (cache.size >= maxEntries) {
        cache.entries.removeIf { now - it.value.cachedAtMs >= ttlMs }
        if (cache.size >= maxEntries) {
            cache.clear()
        }
    }
    cache[key] = NasLeadCacheEntry(result = probed, cachedAtMs = now)
    return probed
}

/**
 * Local disk, HLS playlist rewriting, and SMB NAS streaming routes for [LanDvrCompanionServer]
 * (`VP3-OPS-02`, dead remote-proxy helpers removed per `VP3-OPS-04`).
 */
internal class CompanionStreamHandler(
    private val paths: WindowsPlatformPaths,
    private val prefs: WindowsPreferencesStore,
    private val creds: DesktopCredentialStore,
    private val json: Json,
    private val allowLoopback: Boolean,
    private val getDatabase: () -> DialbirdDatabase,
    private val canAccessRecording: (DialbirdDatabase, Recording, Boolean, OutputStream) -> Boolean,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    /** Shared with [CompanionScheduleHandler] via [LanDvrCompanionServer] (D04). Field name retained for test parity. */
    private val nasLeadCache: ConcurrentHashMap<NasLeadCacheKey, NasLeadCacheEntry> = ConcurrentHashMap(),
    private val smbSizeResultProbe: (SmbDvrConfig, String) -> SmbSizeResult = { cfg, rel ->
        SmbRecordingStorage.recordingSizeResult(cfg, rel)
    },
    private val smbReadSessionOpener: (SmbDvrConfig, String) -> CompanionSmbReadSession = defaultSmbReadSessionOpener(),
) {
    internal fun invalidateNasLeadCache(recordingId: String? = null) {
        invalidateSharedNasLeadCache(nasLeadCache, recordingId)
    }

    /** D-24 / D04: probes the leading NAS slot via the unified cache (never caching Unreachable). */
    private fun probeLeadingNas(
        rec: Recording,
        localFiles: List<File>,
        smbConfig: SmbDvrConfig,
    ): WindowsRecordingStorage.LeadingNasPartResult {
        if (rec.smbRelativePath.isNullOrBlank()) return WindowsRecordingStorage.LeadingNasPartResult.Absent
        return probeLeadingNasCached(
            cache = nasLeadCache,
            rec = rec,
            localFiles = localFiles,
            smbConfig = smbConfig,
            nowMsProvider = nowMsProvider,
            ttlMs = NAS_LEAD_CACHE_MS,
            maxEntries = 256,
            probe = smbSizeResultProbe,
        )
    }

    private fun writeServiceUnavailableJson(output: OutputStream, message: String) {
        val body = json.encodeToString(
            CompanionErrorDto.serializer(),
            CompanionErrorDto(error = message),
        )
        CompanionHttpCodec.writeJsonResponse(
            output = output,
            code = 503,
            jsonBody = body,
            extraHeaders = "Retry-After: 5\r\n",
        )
    }

    fun routeStreamRequest(
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        output: OutputStream,
    ) {
        val segmentId = (query["segmentId"] ?: query["segment"])?.trim()?.takeIf { it.isNotEmpty() }
        val requestedRev = query["rev"]?.trim()?.takeIf { it.isNotEmpty() }
        if (path.endsWith("/stream")) {
            val id = path.removePrefix("/api/dvr/recordings/").removeSuffix("/stream").trim('/')
            val partIdx = if (segmentId != null) {
                0
            } else {
                CompanionHttpCodec.parsePartIndexParam(query["part"]) ?: run {
                    CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
                    return
                }
            }
            handleStream(
                id = id,
                partIndex = partIdx,
                segmentId = segmentId,
                requestedRev = requestedRev,
                rangeHeader = headers["range"],
                headOnly = method == "HEAD",
                output = output,
            )
            return
        }
        val afterPrefix = path.removePrefix("/api/dvr/recordings/")
        val streamIdx = afterPrefix.indexOf("/stream/")
        val id = if (streamIdx > 0) afterPrefix.substring(0, streamIdx).trim('/') else ""
        val suffix = if (streamIdx >= 0) afterPrefix.substring(streamIdx + "/stream/".length) else ""
        val partIdx = if (segmentId != null) {
            0
        } else {
            CompanionHttpCodec.parsePartIndexParam(query["part"]) ?: run {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
                return
            }
        }
        val fromQueryParam = suffix == "file" && !query["path"].isNullOrBlank()
        val rawRelPath = if (fromQueryParam) {
            query["path"]!!
        } else {
            suffix
        }
        handleStreamFile(
            id = id,
            partIndex = partIdx,
            segmentId = segmentId,
            requestedRev = requestedRev,
            rawRelativePath = rawRelPath,
            alreadyDecoded = fromQueryParam,
            rangeHeader = headers["range"],
            headOnly = method == "HEAD",
            output = output,
        )
    }

    private fun streamNasLeadPart(
        rec: Recording,
        rel: String,
        smbConfig: SmbDvrConfig,
        probeResult: WindowsRecordingStorage.LeadingNasPartResult,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (!smbConfig.isConfigured) {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "SMB NAS storage is not configured")
            return
        }
        if (!rec.matchesSmbConfig(smbConfig)) {
            CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording belongs to a different or unverified NAS share")
            return
        }
        val rawSaf = rec.safDocumentUri?.trim().orEmpty()
        if (rawSaf.startsWith("${SmbRecordingStorage.SMB_URI_SCHEME}://", ignoreCase = true)) {
            val safRel = SmbRecordingStorage.parseSmbRelativePathString(rawSaf)
            val normRel = SmbRecordingStorage.sanitizeRelativeFilePath(rel)
            if (safRel == null || normRel == null || !safRel.equals(normRel, ignoreCase = true)) {
                CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording NAS path mismatch")
                return
            }
        }
        if (probeResult is WindowsRecordingStorage.LeadingNasPartResult.Unreachable) {
            // D04: Return retryable 503 with Retry-After instead of shifting local continuations into slot 0.
            writeServiceUnavailableJson(output, "NAS storage temporarily unavailable")
            return
        }
        var headersSent = false
        runCatching {
            smbReadSessionOpener(smbConfig, rel).use { session ->
                val totalLen = session.fileLength
                val range = CompanionHttpCodec.parseByteRange(rangeHeader, totalLen)
                if (range == null) {
                    CompanionHttpCodec.writeRangeNotSatisfiable(output, totalLen)
                    return
                }
                val (start, end, partial) = range
                val len = if (totalLen == 0L) 0L else (end - start + 1L)
                val extra = if (partial) "Content-Range: bytes $start-$end/$totalLen\r\n" else ""
                headersSent = true
                CompanionHttpCodec.writeHeaders(
                    output = output,
                    code = if (partial) 206 else 200,
                    reason = if (partial) "Partial Content" else "OK",
                    contentType = "video/mp2t",
                    contentLength = len,
                    extraHeaders = "Accept-Ranges: bytes\r\n$extra",
                )
                if (!headOnly && len > 0L) {
                    val buf = ByteArray(64 * 1024)
                    var pos = start
                    var remaining = len
                    while (remaining > 0L) {
                        val toRead = minOf(remaining, buf.size.toLong()).toInt()
                        val read = session.read(pos, buf, 0, toRead)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        pos += read
                        remaining -= read
                    }
                }
                output.flush()
            }
        }.onFailure {
            // Evict any cached Present entry immediately so the next probe sees current NAS health.
            invalidateNasLeadCache(rec.id)
            if (!headersSent) {
                writeServiceUnavailableJson(output, "NAS storage temporarily unavailable")
            }
        }
    }

    private fun handleStream(
        id: String,
        partIndex: Int,
        segmentId: String?,
        requestedRev: String?,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid recording id")
            return
        }
        val db = getDatabase()
        val rec = runBlocking { db.recordingDao().find(id) } ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
            return
        }
        if (!canAccessRecording(db, rec, false, output)) return

        val localFiles = WindowsRecordingStorage.streamPartsForRequest(rec, paths, prefs)
        val smbConfig = creds.getSmbDvrConfig()
        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() }
        val nasProbe = if (rel != null) probeLeadingNas(rec, localFiles, smbConfig) else WindowsRecordingStorage.LeadingNasPartResult.Absent
        // D04: Preserve stable slot indices even when the leading NAS part is confirmed ABSENT so
        // a previously issued `?part=0` URL never silently serves `part1_local`.
        val stableSlots = WindowsRecordingStorage.resolveStableSegmentSlots(rec, localFiles, nasProbe)
        val currentRev = WindowsRecordingStorage.computeSegmentManifestRevision(rec, stableSlots)

        if (requestedRev != null && requestedRev != currentRev) {
            CompanionHttpCodec.writeErrorJson(json, output, 409, "Manifest revision mismatch")
            return
        }

        if (stableSlots.isEmpty()) {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "No recorded media available")
            return
        }

        val slot = if (segmentId != null) {
            stableSlots.firstOrNull { it.segmentId == segmentId } ?: run {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording segment not found")
                return
            }
        } else {
            stableSlots.firstOrNull { it.slotIndex == partIndex } ?: run {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
                return
            }
        }

        if (slot.storage == "nas") {
            val smbRel = slot.smbRelativePath ?: run {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording segment not found")
                return
            }
            if (!smbConfig.isConfigured) {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "SMB NAS storage is not configured")
                return
            }
            if (!rec.matchesSmbConfig(smbConfig)) {
                CompanionHttpCodec.writeErrorJson(json, output, 409, "Recording belongs to a different or unverified NAS share")
                return
            }
            when (slot.status) {
                WindowsRecordingStorage.RecordingSegmentStatus.ABSENT -> {
                    CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording segment not found")
                    return
                }
                WindowsRecordingStorage.RecordingSegmentStatus.UNREACHABLE -> {
                    writeServiceUnavailableJson(output, "NAS storage temporarily unavailable")
                    return
                }
                WindowsRecordingStorage.RecordingSegmentStatus.PRESENT -> {
                    streamNasLeadPart(rec, smbRel, smbConfig, nasProbe, rangeHeader, headOnly, output)
                    return
                }
            }
        }

        val targetFile = slot.localFile
        if (targetFile == null || !targetFile.isFile) {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
            return
        }
        val rewriteSegmentId = if (segmentId != null) slot.segmentId else null
        val rewriteManifestRev = if (segmentId != null) currentRev else null
        serveLocalStreamTarget(
            rec = rec,
            id = id,
            targetFile = targetFile,
            partIndex = slot.slotIndex,
            segmentId = rewriteSegmentId,
            manifestRevision = rewriteManifestRev,
            rangeHeader = rangeHeader,
            headOnly = headOnly,
            output = output,
        )
    }

    private fun serveLocalStreamTarget(
        rec: Recording,
        id: String,
        targetFile: File,
        partIndex: Int,
        segmentId: String? = null,
        manifestRevision: String? = null,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (targetFile.extension.equals("m3u8", ignoreCase = true)) {
            val baseDir = WindowsRecordingStorage.resolveOwnedMediaBaseDir(rec, targetFile, paths, prefs)
            if (baseDir == null) {
                CompanionHttpCodec.writeErrorJson(json, output, 403, "Playlist directory is not owned by recording")
                return
            }
            serveRewrittenHlsPlaylist(
                playlistFile = targetFile,
                baseDir = baseDir,
                currentPlaylistDirRel = "",
                recordingId = id,
                partIndex = partIndex,
                segmentId = segmentId,
                manifestRevision = manifestRevision,
                rangeHeader = rangeHeader,
                headOnly = headOnly,
                output = output,
            )
            return
        }
        streamLocalFile(targetFile, rangeHeader, headOnly, output)
    }

    private fun handleStreamFile(
        id: String,
        partIndex: Int,
        segmentId: String?,
        requestedRev: String?,
        rawRelativePath: String,
        alreadyDecoded: Boolean,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 400, "Invalid recording id")
            return
        }
        val db = getDatabase()
        val rec = runBlocking { db.recordingDao().find(id) } ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording not found")
            return
        }
        if (!canAccessRecording(db, rec, false, output)) return
        val localFiles = WindowsRecordingStorage.streamPartsForRequest(rec, paths, prefs)
        val smbConfig = creds.getSmbDvrConfig()
        val nasProbe = if (!rec.smbRelativePath.isNullOrBlank()) {
            probeLeadingNas(rec, localFiles, smbConfig)
        } else {
            WindowsRecordingStorage.LeadingNasPartResult.Absent
        }
        // D-24 / D04: Preserve slot 0 for any leading NAS slot (Present, Unreachable, or Absent);
        // NAS parts are single files without HLS siblings.
        val stableSlots = WindowsRecordingStorage.resolveStableSegmentSlots(rec, localFiles, nasProbe)
        val currentRev = WindowsRecordingStorage.computeSegmentManifestRevision(rec, stableSlots)
        if (requestedRev != null && requestedRev != currentRev) {
            CompanionHttpCodec.writeErrorJson(json, output, 409, "Manifest revision mismatch")
            return
        }
        val matchedSlot = if (segmentId != null) {
            stableSlots.firstOrNull { it.segmentId == segmentId }
        } else {
            stableSlots.firstOrNull { it.slotIndex == partIndex }
        }
        val targetFile = matchedSlot?.takeIf { it.storage == "local" }?.localFile
        if (targetFile == null || !targetFile.isFile) {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "No recorded media available")
            return
        }
        val effectivePartIndex = matchedSlot.slotIndex
        val baseDir = WindowsRecordingStorage.resolveOwnedMediaBaseDir(rec, targetFile, paths, prefs)
        if (baseDir == null) {
            CompanionHttpCodec.writeErrorJson(json, output, 403, "Sibling media access is forbidden for single-file recordings")
            return
        }

        val resolved = resolveContainedMediaFile(
            baseDir = baseDir,
            currentDirRel = "",
            rawRelativeUri = rawRelativePath,
            alreadyDecoded = alreadyDecoded,
        )
        if (resolved == null) {
            CompanionHttpCodec.writeErrorJson(json, output, 403, "Invalid or forbidden HLS sibling path")
            return
        }
        val (siblingFile, canonicalRelPath) = resolved
        if (!siblingFile.isFile) {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "HLS sibling file not found")
            return
        }
        if (siblingFile.extension.equals("m3u8", ignoreCase = true)) {
            val subDirRel = canonicalRelPath.substringBeforeLast('/', "")
            serveRewrittenHlsPlaylist(
                playlistFile = siblingFile,
                baseDir = baseDir,
                currentPlaylistDirRel = subDirRel,
                recordingId = id,
                partIndex = effectivePartIndex,
                segmentId = if (segmentId != null) matchedSlot.segmentId else null,
                manifestRevision = if (segmentId != null) currentRev else null,
                rangeHeader = rangeHeader,
                headOnly = headOnly,
                output = output,
            )
            return
        }
        streamLocalFile(siblingFile, rangeHeader, headOnly, output)
    }

    private fun serveRewrittenHlsPlaylist(
        playlistFile: File,
        baseDir: File,
        currentPlaylistDirRel: String,
        recordingId: String,
        partIndex: Int,
        segmentId: String? = null,
        manifestRevision: String? = null,
        rangeHeader: String?,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        val rawText = runCatching { java.nio.file.Files.readString(playlistFile.toPath(), Charsets.UTF_8) }.getOrNull() ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 500, "Failed reading HLS playlist")
            return
        }
        val rewritten = rewriteLocalHlsPlaylist(
            manifestText = rawText,
            baseDir = baseDir,
            currentPlaylistDirRel = currentPlaylistDirRel,
            recordingId = recordingId,
            partIndex = partIndex,
            allowLoopback = allowLoopback,
            segmentId = segmentId,
            manifestRevision = manifestRevision,
        )
        val bytes = rewritten.toByteArray(Charsets.UTF_8)
        val range = CompanionHttpCodec.parseByteRange(rangeHeader, bytes.size.toLong())
        if (range == null) {
            CompanionHttpCodec.writeRangeNotSatisfiable(output, bytes.size.toLong())
            return
        }
        val (start, end, partial) = range
        val len = if (bytes.isEmpty()) 0L else (end - start + 1L)
        val extra = if (partial) "Content-Range: bytes $start-$end/${bytes.size}\r\n" else ""
        CompanionHttpCodec.writeHeaders(
            output = output,
            code = if (partial) 206 else 200,
            reason = if (partial) "Partial Content" else "OK",
            contentType = "application/vnd.apple.mpegurl; charset=utf-8",
            contentLength = len,
            extraHeaders = "Accept-Ranges: bytes\r\n$extra",
        )
        if (!headOnly && len > 0L) {
            output.write(bytes, start.toInt(), len.toInt())
        }
        output.flush()
    }

    private fun streamLocalFile(file: File, rangeHeader: String?, headOnly: Boolean, output: OutputStream) {
        val totalLen = file.length()
        val range = CompanionHttpCodec.parseByteRange(rangeHeader, totalLen)
        if (range == null) {
            CompanionHttpCodec.writeRangeNotSatisfiable(output, totalLen)
            return
        }
        val (start, end, partial) = range
        val len = if (totalLen == 0L) 0L else (end - start + 1L)
        val mime = mimeTypeForMediaFile(file)
        val extra = if (partial) "Content-Range: bytes $start-$end/$totalLen\r\n" else ""
        CompanionHttpCodec.writeHeaders(
            output = output,
            code = if (partial) 206 else 200,
            reason = if (partial) "Partial Content" else "OK",
            contentType = mime,
            contentLength = len,
            extraHeaders = "Accept-Ranges: bytes\r\n$extra",
        )
        if (!headOnly && len > 0L) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var remaining = len
                while (remaining > 0L) {
                    val n = raf.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    remaining -= n
                }
            }
        }
        output.flush()
    }

    companion object {
        private const val NAS_LEAD_CACHE_MS = 60_000L

        internal fun defaultSmbReadSessionOpener(): (SmbDvrConfig, String) -> CompanionSmbReadSession = { cfg, rel ->
            val handle = SmbRecordingStorage.openReadSession(cfg, rel)
            object : CompanionSmbReadSession {
                override val fileLength: Long get() = handle.fileLength
                override fun read(offset: Long, buffer: ByteArray, dstOffset: Int, length: Int): Int =
                    handle.read(offset, buffer, dstOffset, length)
                override fun close() = handle.close()
            }
        }
        private val EXPLICIT_SCHEME_RE = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
        private val URI_ATTR_RE = Regex("""URI="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val DRIVE_PREFIX_RE = Regex("""^[A-Za-z]:.*""")
        private val PLAIN_FILENAME_RE = Regex("""^[A-Za-z0-9_-]+\.[A-Za-z0-9]+$""")
        private val SAFE_RELATIVE_MEDIA_PATH_RE = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]*(?:/[A-Za-z0-9][A-Za-z0-9._-]*)*$""")

        val ALLOWED_HLS_MEDIA_EXTENSIONS: Set<String> = setOf(
            "m3u8",
            "ts",
            "m4s",
            "mp4",
            "m4a",
            "m4v",
            "aac",
            "vtt",
            "srt",
            "key",
            "bin",
        )

        fun mimeTypeForMediaFile(file: File): String = when (file.extension.lowercase(Locale.ROOT)) {
            "m3u8" -> "application/vnd.apple.mpegurl; charset=utf-8"
            "ts" -> "video/mp2t"
            "m4s" -> "video/iso.segment"
            "mp4", "m4a", "m4v" -> "video/mp4"
            "aac" -> "audio/aac"
            "vtt" -> "text/vtt; charset=utf-8"
            "srt" -> "application/x-subrip; charset=utf-8"
            "key", "bin" -> "application/octet-stream"
            else -> "application/octet-stream"
        }

        private fun decodePercentPathStrict(raw: String): String? {
            if ('%' !in raw) return raw
            val bytes = ArrayList<Byte>(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '%') {
                    if (i + 2 >= raw.length) return null
                    val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
                    val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
                    val b = ((hi shl 4) or lo).toByte()
                    if (b == 0.toByte()) return null
                    bytes.add(b)
                    i += 3
                } else {
                    for (b in ch.toString().toByteArray(Charsets.UTF_8)) bytes.add(b)
                    i++
                }
            }
            return runCatching {
                bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
            }.getOrNull()
        }

        /**
         * Resolves a relative HLS sibling path against [baseDir] + [currentDirRel], validating that
         * the canonicalized path remains strictly inside [baseDir] and uses an allowlisted media/HLS extension.
         */
        fun resolveContainedMediaFile(
            baseDir: File,
            currentDirRel: String,
            rawRelativeUri: String,
            alreadyDecoded: Boolean = false,
        ): Pair<File, String>? {
            val baseCanonical = runCatching { baseDir.canonicalFile }.getOrNull() ?: return null
            val basePath = baseCanonical.toPath().normalize()
            return resolveContainedMediaFileWithBase(
                baseCanonical = baseCanonical,
                basePath = basePath,
                currentDirRel = currentDirRel,
                rawRelativeUri = rawRelativeUri,
                allowPlainFilenameFastPath = false,
                alreadyDecoded = alreadyDecoded,
            )
        }

        private fun resolveContainedMediaFileWithBase(
            baseCanonical: File,
            basePath: java.nio.file.Path,
            currentDirRel: String,
            rawRelativeUri: String,
            allowPlainFilenameFastPath: Boolean,
            alreadyDecoded: Boolean = false,
        ): Pair<File, String>? {
            val cleanQueryless = rawRelativeUri.trim().substringBefore('?').substringBefore('#')
            if (cleanQueryless.isEmpty()) return null
            if (cleanQueryless.any { it.code < 0x20 || it == '\u007F' }) return null
            // P23: Fast path for plain filenames and safe slash-separated relative paths during playlist
            // rewriting (no '%', no '\\', no '.'/'..', no drive prefix) — serving still canonicalizes strictly.
            if (allowPlainFilenameFastPath &&
                '%' !in cleanQueryless &&
                '\\' !in cleanQueryless &&
                !cleanQueryless.startsWith("/") &&
                !DRIVE_PREFIX_RE.matches(cleanQueryless) &&
                (currentDirRel.isBlank() || SAFE_RELATIVE_MEDIA_PATH_RE.matches(currentDirRel)) &&
                (PLAIN_FILENAME_RE.matches(cleanQueryless) || SAFE_RELATIVE_MEDIA_PATH_RE.matches(cleanQueryless))
            ) {
                val combinedRel = if (currentDirRel.isBlank()) cleanQueryless else "$currentDirRel/$cleanQueryless"
                val dot = combinedRel.lastIndexOf('.')
                val ext = if (dot > combinedRel.lastIndexOf('/')) {
                    combinedRel.substring(dot + 1).lowercase(Locale.ROOT)
                } else ""
                if (ext in ALLOWED_HLS_MEDIA_EXTENSIONS) {
                    return File(baseCanonical, combinedRel) to combinedRel
                }
                return null
            }
            val decoded = if (alreadyDecoded) {
                cleanQueryless
            } else {
                decodePercentPathStrict(cleanQueryless) ?: return null
            }
            if (decoded.any { it.code < 0x20 || it == '\u007F' }) return null
            if (decoded.isEmpty() || decoded.startsWith("/") || '\\' in decoded) return null
            if (DRIVE_PREFIX_RE.matches(decoded)) return null

            val currentDir = if (currentDirRel.isBlank()) {
                baseCanonical
            } else {
                File(baseCanonical, currentDirRel)
            }
            val candidateCanonical = runCatching { File(currentDir, decoded).canonicalFile }.getOrNull() ?: return null
            val candidatePath = candidateCanonical.toPath().normalize()
            if (!candidatePath.startsWith(basePath) || candidatePath == basePath) return null

            val ext = candidateCanonical.extension.lowercase(Locale.ROOT)
            if (ext !in ALLOWED_HLS_MEDIA_EXTENSIONS) return null

            val rel = basePath.relativize(candidatePath).toString().replace('\\', '/')
            if (rel.isEmpty() || rel.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                return null
            }
            return candidateCanonical to rel
        }

        fun rewriteLocalHlsPlaylist(
            manifestText: String,
            baseDir: File,
            currentPlaylistDirRel: String,
            recordingId: String,
            partIndex: Int,
            allowLoopback: Boolean = false,
            segmentId: String? = null,
            manifestRevision: String? = null,
        ): String {
            val encodedId = java.net.URLEncoder.encode(recordingId, Charsets.UTF_8).replace("+", "%20")
            val baseCanonical = runCatching { baseDir.canonicalFile }.getOrNull() ?: baseDir.absoluteFile
            val basePath = baseCanonical.toPath().normalize()
            return rewriteHlsLines(manifestText) { rawUri ->
                rewriteLocalPlaylistUri(
                    rawUri = rawUri,
                    baseCanonical = baseCanonical,
                    basePath = basePath,
                    currentPlaylistDirRel = currentPlaylistDirRel,
                    encodedId = encodedId,
                    partIndex = partIndex,
                    allowLoopback = allowLoopback,
                    segmentId = segmentId,
                    manifestRevision = manifestRevision,
                )
            }
        }

        private fun rewriteHlsLines(
            manifestText: String,
            uriRewriter: (String) -> String?,
        ): String {
            val lines = manifestText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            val out = ArrayList<String>(lines.size)
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) {
                    out.add(line)
                    continue
                }
                if (trimmed.startsWith("#")) {
                    if (trimmed.contains("URI=\"", ignoreCase = true)) {
                        val rewrittenTag = URI_ATTR_RE.replace(line) { mr ->
                            val rawUri = mr.groupValues[1]
                            val rewritten = uriRewriter(rawUri)
                            if (rewritten != null) "URI=\"$rewritten\"" else "URI=\"\""
                        }
                        out.add(rewrittenTag)
                    } else {
                        out.add(line)
                    }
                } else {
                    val rewritten = uriRewriter(trimmed)
                    if (rewritten != null) {
                        out.add(rewritten)
                    }
                }
            }
            return out.joinToString("\n")
        }

        private fun rewriteLocalPlaylistUri(
            rawUri: String,
            baseCanonical: File,
            basePath: java.nio.file.Path,
            currentPlaylistDirRel: String,
            encodedId: String,
            partIndex: Int,
            allowLoopback: Boolean,
            segmentId: String? = null,
            manifestRevision: String? = null,
        ): String? {
            val trimmed = rawUri.trim()
            if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it == '\u007F' }) return null
            val schemeMatch = EXPLICIT_SCHEME_RE.find(trimmed)
            if (schemeMatch != null) {
                val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") return null
                val ok = StreamUrlResolver.isSafeHttpUrl(trimmed) || (allowLoopback && StreamUrlResolver.isLoopbackHttpUrl(trimmed))
                return if (ok) trimmed else null
            }
            val (_, canonicalRel) = resolveContainedMediaFileWithBase(
                baseCanonical = baseCanonical,
                basePath = basePath,
                currentDirRel = currentPlaylistDirRel,
                rawRelativeUri = trimmed,
                allowPlainFilenameFastPath = true,
            ) ?: return null
            val encodedPath = canonicalRel.split('/').joinToString("/") { seg ->
                java.net.URLEncoder.encode(seg, Charsets.UTF_8).replace("+", "%20")
            }
            val cleanSeg = segmentId?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanSeg != null) {
                val encodedSeg = java.net.URLEncoder.encode(cleanSeg, Charsets.UTF_8).replace("+", "%20")
                val revQuery = manifestRevision?.trim()?.takeIf { it.isNotEmpty() }?.let { rev ->
                    val encodedRev = java.net.URLEncoder.encode(rev, Charsets.UTF_8).replace("+", "%20")
                    "&rev=$encodedRev"
                }.orEmpty()
                return "/api/dvr/recordings/$encodedId/stream/$encodedPath?segment=$encodedSeg$revQuery"
            }
            return "/api/dvr/recordings/$encodedId/stream/$encodedPath?part=$partIndex"
        }
    }
}
