package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val MAX_LIVE_FANOUT_SUBSCRIBERS = 4
private const val LIVE_FANOUT_POLL_TIMEOUT_MS = 15_000L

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
) {
    /** recording id + NAS path -> (probe time, leading NAS part); avoids an SMB size probe per range/segment request. */
    private val nasLeadCache = ConcurrentHashMap<String, Pair<Long, String?>>()
    private val activeLiveFanOutSubscribers = java.util.concurrent.atomic.AtomicInteger(0)

    /** D-24: the NAS part that plays before [localFiles] (see [WindowsRecordingStorage.leadingNasPartRelativePath]). */
    private fun leadingNasPart(rec: Recording, localFiles: List<File>): String? {
        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() }
        if (localFiles.isEmpty() || rel == null) return null
        val key = "${rec.id}|$rel"
        val now = System.currentTimeMillis()
        nasLeadCache[key]?.let { (probedAt, lead) -> if (now - probedAt in 0 until NAS_LEAD_CACHE_MS) return lead }
        val lead = runCatching {
            WindowsRecordingStorage.leadingNasPartRelativePath(rec, localFiles, creds.getSmbDvrConfig())
        }.getOrNull()
        if (nasLeadCache.size > 256) nasLeadCache.clear()
        nasLeadCache[key] = now to lead
        return lead
    }

    fun routeStreamRequest(
        method: String,
        path: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        output: OutputStream,
    ) {
        if (path.endsWith("/live")) {
            val id = path.removePrefix("/api/dvr/recordings/").removeSuffix("/live").trim('/')
            handleLiveFanOut(id, headOnly = method == "HEAD", output = output)
            return
        }
        if (path.endsWith("/stream")) {
            val id = path.removePrefix("/api/dvr/recordings/").removeSuffix("/stream").trim('/')
            val partIdx = CompanionHttpCodec.parsePartIndexParam(query["part"]) ?: run {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
                return
            }
            handleStream(id, partIdx, headers["range"], headOnly = method == "HEAD", output = output)
            return
        }
        val afterPrefix = path.removePrefix("/api/dvr/recordings/")
        val streamIdx = afterPrefix.indexOf("/stream/")
        val id = if (streamIdx > 0) afterPrefix.substring(0, streamIdx).trim('/') else ""
        val suffix = if (streamIdx >= 0) afterPrefix.substring(streamIdx + "/stream/".length) else ""
        val partIdx = CompanionHttpCodec.parsePartIndexParam(query["part"]) ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
            return
        }
        val rawRelPath = if (suffix == "file" && !query["path"].isNullOrBlank()) {
            query["path"]!!
        } else {
            suffix
        }
        handleStreamFile(
            id = id,
            partIndex = partIdx,
            rawRelativePath = rawRelPath,
            rangeHeader = headers["range"],
            headOnly = method == "HEAD",
            output = output,
        )
    }

    private fun handleLiveFanOut(
        id: String,
        headOnly: Boolean,
        output: OutputStream,
    ) {
        if (!WindowsTaskScheduler.isValidRecordingId(id)) {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Active recording not found")
            return
        }
        val db = getDatabase()
        val rec = runBlocking { db.recordingDao().find(id) } ?: run {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "Active recording not found")
            return
        }
        if (!canAccessRecording(db, rec, false, output)) return
        if (activeLiveFanOutSubscribers.incrementAndGet() > MAX_LIVE_FANOUT_SUBSCRIBERS) {
            activeLiveFanOutSubscribers.decrementAndGet()
            CompanionHttpCodec.writeErrorJson(json, output, 503, "Too many live fan-out viewers")
            return
        }
        try {
            val owner = "companion-${System.identityHashCode(output)}"
            val sub = WindowsDvrExecutor.subscribeActiveCapture(id, owner, Thread.currentThread().id.toString())
            if (sub == null) {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording is not currently capturing live TS")
                return
            }
            sub.use { active ->
                val headers = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: video/mp2t\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.US_ASCII))
                output.flush()
                if (headOnly) return
                var idlePolls = 0
                while (true) {
                    val chunk = active.subscriber.pollNext(LIVE_FANOUT_POLL_TIMEOUT_MS)
                    if (chunk == null) {
                        if (active.subscriber.isClosedAndDrained() || ++idlePolls >= 8) break
                        continue
                    }
                    idlePolls = 0
                    output.write(chunk)
                    output.flush()
                }
            }
        } catch (_: java.io.IOException) {
            // Client disconnected; clean up subscription and lease via `use`.
        } finally {
            activeLiveFanOutSubscribers.decrementAndGet()
        }
    }

    private fun handleStream(
        id: String,
        partIndex: Int,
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

        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(rec, paths, prefs)
        // D-24: same part order as the GUI: a NAS first part is part 0, the local parts follow it.
        val nasLeads = leadingNasPart(rec, localFiles) != null
        if (localFiles.isNotEmpty() && !(nasLeads && partIndex == 0)) {
            val targetFile = localFiles.getOrNull(if (nasLeads) partIndex - 1 else partIndex)
            if (targetFile == null || !targetFile.isFile) {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
                return
            }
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
                    rangeHeader = rangeHeader,
                    headOnly = headOnly,
                    output = output,
                )
                return
            }
            streamLocalFile(targetFile, rangeHeader, headOnly, output)
            return
        }

        val rel = rec.smbRelativePath?.takeIf { it.isNotBlank() }
        val smbConfig = creds.getSmbDvrConfig()
        if (rel != null) {
            if (!smbConfig.isConfigured) {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "SMB NAS storage is not configured")
                return
            }
            if (partIndex != 0) {
                CompanionHttpCodec.writeErrorJson(json, output, 404, "Recording part not found")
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
            var headersSent = false
            runCatching {
                SmbRecordingStorage.openReadSession(smbConfig, rel).use { session ->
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
                if (!headersSent) {
                    CompanionHttpCodec.writeErrorJson(json, output, 502, "SMB read error")
                }
            }
            return
        }

        CompanionHttpCodec.writeErrorJson(json, output, 404, "No recorded media available")
    }

    private fun handleStreamFile(
        id: String,
        partIndex: Int,
        rawRelativePath: String,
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
        val localFiles = WindowsRecordingStorage.resolveLocalPlayableFiles(rec, paths, prefs)
        // Part indexes count a leading NAS part (D-24); NAS parts are single files without HLS siblings.
        val localIndex = if (leadingNasPart(rec, localFiles) != null) partIndex - 1 else partIndex
        val targetFile: File? = localFiles.getOrNull(localIndex)
        if (targetFile == null || !targetFile.isFile) {
            CompanionHttpCodec.writeErrorJson(json, output, 404, "No recorded media available")
            return
        }
        val baseDir = WindowsRecordingStorage.resolveOwnedMediaBaseDir(rec, targetFile, paths, prefs)
        if (baseDir == null) {
            CompanionHttpCodec.writeErrorJson(json, output, 403, "Sibling media access is forbidden for single-file recordings")
            return
        }

        val resolved = resolveContainedMediaFile(
            baseDir = baseDir,
            currentDirRel = "",
            rawRelativeUri = rawRelativePath,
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
                partIndex = partIndex,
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
        ): Pair<File, String>? {
            val baseCanonical = runCatching { baseDir.canonicalFile }.getOrNull() ?: return null
            val basePath = baseCanonical.toPath().normalize()
            return resolveContainedMediaFileWithBase(
                baseCanonical = baseCanonical,
                basePath = basePath,
                currentDirRel = currentDirRel,
                rawRelativeUri = rawRelativeUri,
                allowPlainFilenameFastPath = false,
            )
        }

        private fun resolveContainedMediaFileWithBase(
            baseCanonical: File,
            basePath: java.nio.file.Path,
            currentDirRel: String,
            rawRelativeUri: String,
            allowPlainFilenameFastPath: Boolean,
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
            val decoded = decodePercentPathStrict(cleanQueryless) ?: return null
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
            return "/api/dvr/recordings/$encodedId/stream/$encodedPath?part=$partIndex"
        }
    }
}
