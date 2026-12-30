package com.dialbird.app.vod

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.net.urlEncodeFormUtf8
import com.dialbird.app.data.platformNormalizeNfkd
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexExternalSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Buffer
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

/**
 * Handles strict same-origin Plex subtitle sidecar & poster fetching, URL/sidecar auth sanitization,
 * case-insensitive download error redaction, and safe offline file naming/atomic promotion.
 */
internal object OfflineSidecarFetcher {
    private const val CHUNK_BYTES = 64L * 1024L
    private const val MAX_SUBTITLE_BYTES = 32L * 1024L * 1024L
    private const val MAX_POSTER_BYTES = 4L * 1024L * 1024L
    private val ALLOWED_EXTS = setOf("mp4", "mkv", "ts", "m4v", "webm", "avi", "mov")
    private val DISALLOWED_FILENAME_CHAR_RE = Regex("""[^A-Za-z0-9._\- ()]+""")
    private val MULTI_UNDERSCORE_RE = Regex("""_+""")
    internal val plexJson = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

    private val PLACEHOLDER_VALUES = setOf(
        StreamUrlResolver.PLACEHOLDER_TOKEN,
        StreamUrlResolver.PLACEHOLDER_XTREAM_USER,
        StreamUrlResolver.PLACEHOLDER_XTREAM_PASS,
        StreamUrlResolver.PLACEHOLDER_BASIC_AUTH,
    )
    private const val PLEX_LIBRARY_PATH = "/library/"
    private val EXTRA_AUTH_QUERY_PARAMS = setOf(
        "x-plex-token",
        "x-emby-token",
        "x-mediabrowser-token",
        "token",
        "tok",
        "api_key",
        "apikey",
        "auth",
        "access_token",
        "auth_token",
        "key",
        "secret",
        "password",
        "pass",
        "pwd",
        "username",
        "user",
        "mac",
        "session",
        "session_id",
        "sessionid",
        "sid",
        "jwt",
        "signature",
        "sig",
    )
    private val AUTH_HEADER_NAMES = setOf(
        "x-plex-token",
        "authorization",
        "proxy-authorization",
        "x-emby-token",
        "x-mediabrowser-token",
        "x-api-key",
        "cookie",
    )
    private val FALLBACK_USERINFO_RE = Regex("""^(https?://)([^/@\s]+@)(.+)$""", RegexOption.IGNORE_CASE)
    private val FALLBACK_QUERY_AUTH_RE = Regex(
        """([?&])(?:x-plex-token|x-emby-token|x-mediabrowser-token|token|tok|api_key|apikey|auth|access_token|auth_token|key|secret|password|pass|pwd|username|user|mac|session|session_id|sessionid|sid|jwt|signature|sig)=[^&#]*""",
        RegexOption.IGNORE_CASE,
    )
    private val AUTH_SCHEME_TOKEN_RE = Regex(
        """^\s*(?:Bearer|Basic|Token)\s+(\S+)""",
        RegexOption.IGNORE_CASE,
    )
    private val QUOTED_TOKEN_PARAM_RE = Regex(
        """\b(?:Token|ApiKey|AccessToken)\s*=\s*"([^"]+)"""",
        RegexOption.IGNORE_CASE,
    )
    private val UNQUOTED_TOKEN_PARAM_RE = Regex(
        """\b(?:Token|ApiKey|AccessToken)\s*=\s*([^,\s;"]+)""",
        RegexOption.IGNORE_CASE,
    )

    fun sanitizeAsciiFileComponent(raw: String, maxLen: Int, fallback: String): String {
        val decomposed = platformNormalizeNfkd(raw.trim())
        val strippedMarks = buildString(decomposed.length) {
            for (ch in decomposed) {
                if (ch.category != CharCategory.NON_SPACING_MARK) append(ch)
            }
        }
        return strippedMarks
            .replace(DISALLOWED_FILENAME_CHAR_RE, "_")
            .replace("..", "_")
            .replace(MULTI_UNDERSCORE_RE, "_")
            .trim('_', ' ', '.')
            .take(maxLen)
            .ifBlank { fallback }
    }

    fun sanitizeIdComponent(raw: String): String {
        val clean = sanitizeAsciiFileComponent(raw, 160, "vod")
        require(clean.isNotBlank() && clean != "." && clean != "..") { "Invalid download ID" }
        return clean
    }

    private fun compactIdForFileName(downloadId: String): String {
        val clean = sanitizeIdComponent(downloadId)
        if (clean.length <= 32) return clean
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (ch in clean) {
            hash = (hash xor ch.code.toLong()) * 1099511628211L
        }
        val hex = hash.toULong().toString(16).padStart(16, '0')
        return "${clean.take(12)}_${hex}_${clean.takeLast(8)}"
    }

    fun sanitizeDownloadFileName(downloadId: String, title: String, containerExt: String): String {
        val idPart = compactIdForFileName(downloadId)
        val titlePart = sanitizeAsciiFileComponent(title, 64, "video")
        val ext = containerExt.trim().lowercase().takeIf { it in ALLOWED_EXTS } ?: "mp4"
        return "${titlePart}_$idPart.$ext"
    }

    fun resolveSafeSiblingPath(downloadsDir: Path, downloadId: String, suffix: String, ext: String): Path {
        val normalizedDir = downloadsDir.normalized()
        val idPart = compactIdForFileName(downloadId)
        val suffixPart = sanitizeAsciiFileComponent(suffix, 32, "sidecar")
        val cleanExt = ext.trim().lowercase().filter { it.isLetterOrDigit() }.take(8).ifBlank { "bin" }
        val candidate = (normalizedDir / "${idPart}_${suffixPart}.$cleanExt").normalized()
        require(candidate.parent == normalizedDir) { "Resolved sibling path escaped downloads directory" }
        return candidate
    }

    fun isPathInsideDir(rawPath: String, normalizedDir: Path): Boolean {
        val clean = rawPath.trim()
        if (clean.isEmpty() || clean.startsWith("http://", true) || clean.startsWith("https://", true)) return false
        return runCatching { clean.toPath().normalized().parent == normalizedDir }.getOrDefault(false)
    }

    /**
     * H10: Resolves a stored local download/sidecar path relative to [normalizedDir], rebasing stale
     * absolute paths (e.g. after an iOS/tvOS data-container UUID move on app update) to `normalizedDir / name`
     * when that file (or its `.part` file if [checkPartSuffix]) exists inside [normalizedDir].
     * Never rebases paths containing `..` traversal segments.
     */
    fun rebasePathIntoDir(
        rawPath: String,
        normalizedDir: Path,
        fileSystem: FileSystem,
        checkPartSuffix: Boolean = false,
    ): Path? {
        val candidate = pathInDirOrNull(rawPath, normalizedDir) ?: return null
        if (isPathInsideDir(rawPath, normalizedDir)) return candidate
        if (fileSystem.exists(candidate)) return candidate
        if (checkPartSuffix && fileSystem.exists("${candidate}.part".toPath())) return candidate
        return null
    }

    private fun pathInDirOrNull(rawPath: String, normalizedDir: Path): Path? {
        val clean = rawPath.trim()
        if (clean.isEmpty() || clean.startsWith("http://", true) || clean.startsWith("https://", true)) return null
        if (clean.split('/', '\\').any { it == ".." }) return null
        val parsed = runCatching { clean.toPath().normalized() }.getOrNull() ?: return null
        if (parsed.parent == normalizedDir) return parsed
        val name = parsed.name.trim()
        if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name) return null
        return (normalizedDir / name).normalized().takeIf { it.parent == normalizedDir }
    }

    fun rebaseEntryIfNeeded(
        entry: VodDownloadEntity,
        normalizedDir: Path,
        fileSystem: FileSystem,
    ): Pair<VodDownloadEntity, Path?> {
        val targetPath = rebasePathIntoDir(entry.localPath, normalizedDir, fileSystem, checkPartSuffix = true)
            ?: return entry to null
        return rebaseEntryOnto(entry, targetPath, normalizedDir, fileSystem) to targetPath
    }

    /**
     * Like [rebaseEntryIfNeeded], but an unfinished row does not need an existing file: a paused
     * transcode or a queued download has no `.part`, and must still start in the current directory.
     */
    fun rebaseEntryForDownload(
        entry: VodDownloadEntity,
        normalizedDir: Path,
        fileSystem: FileSystem,
    ): Pair<VodDownloadEntity, Path?> {
        val (rebased, existingPath) = rebaseEntryIfNeeded(entry, normalizedDir, fileSystem)
        if (existingPath != null || entry.status == VodDownloadEntity.STATUS_COMPLETED) return rebased to existingPath
        val targetPath = pathInDirOrNull(entry.localPath, normalizedDir) ?: return entry to null
        return rebaseEntryOnto(entry, targetPath, normalizedDir, fileSystem) to targetPath
    }

    private fun rebaseEntryOnto(
        entry: VodDownloadEntity,
        targetPath: Path,
        normalizedDir: Path,
        fileSystem: FileSystem,
    ): VodDownloadEntity {
        val nextLocalPath = targetPath.toString()
        val nextPosterUrl = if (entry.posterUrl.isNotBlank() &&
            !entry.posterUrl.startsWith("http://", true) &&
            !entry.posterUrl.startsWith("https://", true)
        ) {
            rebasePathIntoDir(entry.posterUrl, normalizedDir, fileSystem, checkPartSuffix = false)?.toString()
                ?: entry.posterUrl
        } else {
            entry.posterUrl
        }
        val nextSidecarsJson = if (entry.subtitleSidecarsJson.isNotBlank() && entry.subtitleSidecarsJson != "[]") {
            val decoded = OfflineSidecarCodec.decode(entry.subtitleSidecarsJson)
            if (decoded.isNotEmpty()) {
                var sidecarChanged = false
                val updated = decoded.map { sub ->
                    val rawSub = sub.url.trim()
                    val isRemote = rawSub.startsWith("http://", true) || rawSub.startsWith("https://", true)
                    val rebased = when {
                        !isRemote && rawSub.isNotEmpty() ->
                            rebasePathIntoDir(rawSub, normalizedDir, fileSystem, checkPartSuffix = false)
                                ?: sub.localFileName.takeIf { it.isNotBlank() }?.let {
                                    rebasePathIntoDir(it, normalizedDir, fileSystem, checkPartSuffix = false)
                                }
                        sub.localFileName.isNotBlank() && sub.isAcquired ->
                            rebasePathIntoDir(sub.localFileName, normalizedDir, fileSystem, checkPartSuffix = false)
                        else -> null
                    }
                    if (rebased != null) {
                        val rebasedStr = rebased.toString()
                        val nextName = rebased.name
                        if (rebasedStr != sub.url || nextName != sub.localFileName || !sub.isAcquired) {
                            sidecarChanged = true
                            sub.copy(
                                url = rebasedStr,
                                localFileName = nextName,
                                acquisitionState = OfflineSubtitleSidecar.STATE_ACQUIRED,
                            )
                        } else {
                            sub
                        }
                    } else {
                        sub
                    }
                }
                if (sidecarChanged) {
                    OfflineSidecarCodec.encode(updated)
                } else {
                    entry.subtitleSidecarsJson
                }
            } else {
                entry.subtitleSidecarsJson
            }
        } else {
            entry.subtitleSidecarsJson
        }
        return if (nextLocalPath != entry.localPath ||
            nextPosterUrl != entry.posterUrl ||
            nextSidecarsJson != entry.subtitleSidecarsJson
        ) {
            entry.copy(
                localPath = nextLocalPath,
                posterUrl = nextPosterUrl,
                subtitleSidecarsJson = nextSidecarsJson,
            )
        } else {
            entry
        }
    }

    /**
     * Moves a stored Plex media or subtitle reference onto [baseUrl], the route in use now. The stored
     * origin is only the route that was active at enqueue time. Returns "" when it is not a Plex library path.
     */
    fun rebasePlexUrlOntoBase(rawUrl: String, baseUrl: String): String {
        val clean = rawUrl.trim()
        val pathAndQuery = if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
            val parsed = clean.toParsedHttpUrlOrNull() ?: return ""
            parsed.encodedPath + parsed.encodedQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
        } else {
            clean
        }
        // Drop any reverse-proxy prefix of the old route. The new base brings its own.
        val libraryIndex = pathAndQuery.substringBefore('?').indexOf(PLEX_LIBRARY_PATH)
        if (libraryIndex < 0) return ""
        return stripAuthFromUrl(
            PlexClient.resolveServerRelativeUrl(baseUrl, pathAndQuery.substring(libraryIndex)),
        )
    }

    /** Remote sidecars must share the media request's origin, or they are skipped after a route change. */
    fun rebasePlexSidecarsOntoRequest(rawJson: String, requestUrl: String): String {
        if (rawJson.isBlank() || rawJson.trim() == "[]") return rawJson
        val base = requestUrl.trim().substringBefore('?').substringBefore(PLEX_LIBRARY_PATH, missingDelimiterValue = "")
        if (base.isEmpty()) return rawJson
        val sidecars = OfflineSidecarCodec.decode(rawJson)
        if (sidecars.isEmpty()) return rawJson
        val rebased = sidecars.map { sub ->
            val url = sub.url.trim()
            val isRemote = url.startsWith("http://", true) || url.startsWith("https://", true)
            val moved = if (isRemote && !isStrictSameOrigin(url, requestUrl)) rebasePlexUrlOntoBase(url, base) else ""
            if (moved.isEmpty()) sub else sub.copy(url = moved)
        }
        if (rebased == sidecars) return rawJson
        return OfflineSidecarCodec.encode(rebased)
    }

    fun usedStorageBytes(
        fileSystem: FileSystem,
        normalizedDir: Path,
        excludePaths: Set<Path> = emptySet(),
    ): Long {
        val excluded = excludePaths.mapTo(HashSet()) { it.normalized() }
        val children = fileSystem.listOrNull(normalizedDir).orEmpty()
        var total = 0L
        for (child in children) {
            val norm = child.normalized()
            if (norm in excluded) continue
            if (norm.name.startsWith(".plex_smart_")) continue
            val meta = fileSystem.metadataOrNull(norm) ?: continue
            if (meta.isRegularFile) {
                total += (meta.size ?: 0L).coerceAtLeast(0L)
            }
        }
        return total
    }

    /**
     * Atomically replaces [target] with [source] without pre-deleting [target] on POSIX filesystems.
     * Falls back to delete-then-move only if `atomicMove` fails while [target] already exists (e.g., Windows).
     */
    fun safeAtomicMove(fileSystem: FileSystem, source: Path, target: Path) {
        try {
            fileSystem.atomicMove(source, target)
        } catch (firstErr: IOException) {
            if (!fileSystem.exists(target)) {
                throw firstErr
            }
            fileSystem.delete(target, mustExist = false)
            fileSystem.atomicMove(source, target)
        }
    }

    /**
     * Strips embedded HTTP userinfo and auth query parameters from [rawUrl] so persisted
     * Room `VodDownloadEntity` rows never store plaintext tokens or passwords.
     * Opaque non-HTTP references (e.g. `xtream:vod:...`) and `{M3U_TOKEN}` placeholders are preserved.
     */
    fun stripAuthFromUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val low = trimmed.lowercase()
        if (!low.startsWith("http://") && !low.startsWith("https://")) {
            return trimmed
        }
        val parsed = trimmed.toParsedHttpUrlOrNull()
        if (parsed != null) {
            val stripUsername = parsed.encodedUsername.isNotEmpty() && parsed.username != StreamUrlResolver.PLACEHOLDER_BASIC_AUTH
            val stripPassword = parsed.encodedPassword.isNotEmpty()
            val keysToRemove = LinkedHashSet<String>()
            for (i in 0 until parsed.querySize) {
                val key = parsed.queryParameterName(i)
                val valStr = parsed.queryParameterValue(i).orEmpty()
                if (valStr in PLACEHOLDER_VALUES) continue
                if (key.lowercase() in EXTRA_AUTH_QUERY_PARAMS ||
                    StreamUrlResolver.isShortCredentialQueryParam(parsed, i)
                ) {
                    keysToRemove.add(key)
                }
            }
            if (!stripUsername && !stripPassword && keysToRemove.isEmpty()) {
                return trimmed
            }
            val builder = parsed.newBuilder()
            if (stripUsername) builder.username("")
            if (stripPassword) builder.password("")
            for (k in keysToRemove) {
                builder.removeAllQueryParameters(k)
            }
            return builder.build().toString()
        }
        var out = FALLBACK_USERINFO_RE.replace(trimmed) { mr -> "${mr.groupValues[1]}${mr.groupValues[3]}" }
        out = FALLBACK_QUERY_AUTH_RE.replace(out) { mr -> mr.groupValues[1] }
            .replace("?&", "?")
            .replace("&&", "&")
            .trimEnd('?', '&')
        return out
    }

    /**
     * Strips embedded credentials from serialized subtitle sidecar JSON.
     * Fails CLOSED by returning `"[]"` on parse or encode failure so raw unsanitized tokens are never persisted.
     */
    fun sanitizeSubtitleSidecarsJson(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return "[]"
        val sidecars = runCatching {
            plexJson.decodeFromString<List<OfflineSubtitleSidecar>>(trimmed)
        }.getOrNull() ?: return "[]"
        if (sidecars.isEmpty()) return "[]"
        val cleaned = sidecars.map { sub ->
            val raw = sub.url.trim()
            if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                sub.copy(url = stripAuthFromUrl(raw))
            } else {
                sub
            }
        }
        return runCatching { plexJson.encodeToString(cleaned) }.getOrDefault("[]")
    }

    fun isStrictSameOrigin(candidateUrl: String, referenceUrl: String): Boolean {
        val a = candidateUrl.toParsedHttpUrlOrNull() ?: return false
        val b = referenceUrl.toParsedHttpUrlOrNull() ?: return false
        if (a.encodedUsername.isNotEmpty() || a.encodedPassword.isNotEmpty()) return false
        val hostA = a.host.trimEnd('.').lowercase()
        val hostB = b.host.trimEnd('.').lowercase()
        val portA = if (a.port > 0) a.port else if (a.isHttps) 443 else 80
        val portB = if (b.port > 0) b.port else if (b.isHttps) 443 else 80
        return a.scheme.equals(b.scheme, ignoreCase = true) &&
            hostA == hostB &&
            portA == portB
    }

    fun filterAuthHeadersForOrigin(
        targetUrl: String,
        trustedOriginUrl: String?,
        headers: Map<String, String>,
    ): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val sameOrigin = !trustedOriginUrl.isNullOrBlank() && isStrictSameOrigin(targetUrl, trustedOriginUrl)
        if (sameOrigin) return headers
        return headers.filterKeys { it.trim().lowercase() !in AUTH_HEADER_NAMES }
    }

    fun extractSensitiveTokensFromHeaders(vararg headerMaps: Map<String, String>?): List<String> {
        val collected = LinkedHashSet<String>()
        for (map in headerMaps) {
            if (map.isNullOrEmpty()) continue
            for ((k, v) in map) {
                val lowKey = k.trim().lowercase()
                if (lowKey !in AUTH_HEADER_NAMES) continue
                val trimmedVal = v.trim()
                if (trimmedVal.isEmpty()) continue
                collected.add(trimmedVal)
                extractSubTokensInto(trimmedVal, isCookieHeader = (lowKey == "cookie"), out = collected)
            }
        }
        return collected.toList()
    }

    private fun extractSubTokensInto(
        rawValue: String,
        isCookieHeader: Boolean,
        out: MutableSet<String>,
    ) {
        AUTH_SCHEME_TOKEN_RE.find(rawValue)?.groupValues?.getOrNull(1)?.trim()?.let { tok ->
            if (tok.length >= 3) out.add(tok)
        }
        for (match in QUOTED_TOKEN_PARAM_RE.findAll(rawValue)) {
            val tok = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (tok.length >= 3) out.add(tok)
        }
        for (match in UNQUOTED_TOKEN_PARAM_RE.findAll(rawValue)) {
            val tok = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (tok.length >= 3) out.add(tok)
        }
        if (isCookieHeader) {
            for (pair in rawValue.split(';')) {
                val eq = pair.indexOf('=')
                if (eq > 0 && eq < pair.lastIndex) {
                    val cookieVal = pair.substring(eq + 1).trim().trim('"')
                    if (cookieVal.length >= 3) out.add(cookieVal)
                }
            }
        }
    }

    fun redactDownloadError(
        rawMessage: String,
        secrets: SourceSecrets,
        extraTokens: Collection<String> = emptyList(),
    ): String {
        var out = StreamUrlResolver.redactSecretsForLog(rawMessage, secrets)
        if (extraTokens.isEmpty()) return out
        val expanded = LinkedHashSet<String>()
        for (tok in extraTokens) {
            val clean = tok.trim()
            if (clean.length >= 3) {
                expanded.add(clean)
                extractSubTokensInto(clean, isCookieHeader = false, out = expanded)
            }
        }
        val sortedTokens = expanded.sortedByDescending { it.length }
        for (clean in sortedTokens) {
            if (clean.length < 3) continue
            out = out.replace(clean, "***")
            val enc = runCatching { urlEncodeFormUtf8(clean) }.getOrNull()
            if (!enc.isNullOrBlank() && enc != clean) {
                out = out.replace(enc, "***")
                if ('+' in enc) {
                    out = out.replace(enc.replace("+", "%20"), "***")
                }
            }
        }
        return out
    }

    fun deleteLocalSidecarsAndPoster(
        entry: VodDownloadEntity,
        normalizedDir: Path,
        fileSystem: FileSystem,
    ) {
        val sidecars = OfflineSidecarCodec.decode(entry.subtitleSidecarsJson)
        for (sub in sidecars) {
            val resolved = rebasePathIntoDir(sub.url, normalizedDir, fileSystem, checkPartSuffix = true)
                ?: sub.localFileName.takeIf { it.isNotBlank() }?.let {
                    rebasePathIntoDir(it, normalizedDir, fileSystem, checkPartSuffix = true)
                }
            if (resolved != null && resolved.parent == normalizedDir) {
                runCatching { fileSystem.delete("${resolved}.part".toPath(), mustExist = false) }
                runCatching { fileSystem.delete(resolved, mustExist = false) }
            }
        }
        val resolvedPoster = rebasePathIntoDir(entry.posterUrl, normalizedDir, fileSystem, checkPartSuffix = true)
        if (resolvedPoster != null && resolvedPoster.parent == normalizedDir) {
            runCatching { fileSystem.delete("${resolvedPoster}.part".toPath(), mustExist = false) }
            runCatching { fileSystem.delete(resolvedPoster, mustExist = false) }
        }
        // Also clean up any deterministic sibling poster/subtitle temp files for this download ID on cancel/delete.
        val idPrefix = runCatching { "${compactIdForFileName(entry.downloadId)}_" }.getOrNull()
        if (idPrefix != null) {
            val children = runCatching { fileSystem.listOrNull(normalizedDir) }.getOrNull().orEmpty()
            for (child in children) {
                val norm = child.normalized()
                if (norm.parent != normalizedDir) continue
                val name = norm.name
                if (name.startsWith(idPrefix) && (name.startsWith("${idPrefix}sub_") || name.startsWith("${idPrefix}poster."))) {
                    runCatching { fileSystem.delete(norm, mustExist = false) }
                }
            }
        }
    }

    fun deleteLocalPlexSidecarsAndPoster(
        entry: VodDownloadEntity,
        normalizedDir: Path,
        fileSystem: FileSystem,
    ) = deleteLocalSidecarsAndPoster(entry, normalizedDir, fileSystem)

    suspend fun downloadSidecarsAndPoster(
        downloadId: String,
        entry: VodDownloadEntity,
        downloadsDir: Path,
        fileSystem: FileSystem,
        openStreamFn: suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse,
        userAgent: String,
        authHeaders: Map<String, String>,
        allowPrivateLan: Boolean,
        posterSourceUrl: String? = null,
        trustedOriginUrl: String? = null,
        remainingQuotaBytes: Long = Long.MAX_VALUE,
        networkAllowed: () -> Boolean = { true },
        onFileCreated: (Path) -> Unit = {},
    ): Pair<String, String> {
        val normalizedDir = downloadsDir.normalized()
        // Never promote posterSourceUrl to effectiveTrustedOrigin when trustedOriginUrl is absent.
        val effectiveTrustedOrigin = trustedOriginUrl?.trim()?.takeIf { it.isNotEmpty() }
        var remainingBudget = remainingQuotaBytes.coerceAtLeast(0L)

        val sidecars = OfflineSidecarCodec.decode(entry.subtitleSidecarsJson)
        val updatedSidecars = if (sidecars.isEmpty()) {
            sidecars
        } else {
            sidecars.mapIndexed { idx, sub ->
                val rawUrl = sub.url.trim()
                val isRemote = rawUrl.startsWith("http://", true) || rawUrl.startsWith("https://", true)
                if (!isRemote) {
                    val existingLocal = rebasePathIntoDir(rawUrl, normalizedDir, fileSystem, checkPartSuffix = false)
                        ?: sub.localFileName.takeIf { it.isNotBlank() }?.let {
                            rebasePathIntoDir(it, normalizedDir, fileSystem, checkPartSuffix = false)
                        }
                    return@mapIndexed if (existingLocal != null && fileSystem.exists(existingLocal)) {
                        sub.copy(
                            url = existingLocal.toString(),
                            localFileName = existingLocal.name,
                            acquisitionState = OfflineSubtitleSidecar.STATE_ACQUIRED,
                        )
                    } else {
                        sub.copy(acquisitionState = OfflineSubtitleSidecar.STATE_MISSING)
                    }
                }
                val cleanRemote = stripAuthFromUrl(rawUrl)
                fun failedSidecar(): OfflineSubtitleSidecar = sub.copy(
                    url = cleanRemote,
                    localFileName = "",
                    acquisitionState = OfflineSubtitleSidecar.STATE_FAILED,
                )
                val normalizedSubUrl = if (entry.sourceId == "plex") {
                    normalizePlexSubtitleDownloadUrl(rawUrl, sub.codec)
                } else {
                    rawUrl
                }
                val parsed = normalizedSubUrl.toParsedHttpUrlOrNull() ?: return@mapIndexed failedSidecar()
                if (!StreamUrlResolver.isSafeHttpUrl(normalizedSubUrl)) return@mapIndexed failedSidecar()
                val isLan = StreamUrlResolver.isPrivateLanHostString(parsed.host) ||
                    LanHostAddressPolicy.isAllowedLanHostString(parsed.host)
                val isSameTrustedOrigin = effectiveTrustedOrigin != null &&
                    isStrictSameOrigin(normalizedSubUrl, effectiveTrustedOrigin)
                // All private-LAN sidecar fetches MUST match trustedOriginUrl strictly (block LAN pivots).
                if (isLan && (!allowPrivateLan || !isSameTrustedOrigin)) return@mapIndexed failedSidecar()
                val effectiveCap = minOf(MAX_SUBTITLE_BYTES, remainingBudget)
                if (effectiveCap <= 0L) return@mapIndexed failedSidecar()
                val scopedHeaders = filterAuthHeadersForOrigin(normalizedSubUrl, effectiveTrustedOrigin, authHeaders)
                val safeSubUrl = if (isSameTrustedOrigin) {
                    normalizedSubUrl
                } else {
                    stripAuthFromUrl(normalizedSubUrl)
                }
                val ext = subtitleExtensionForCodec(sub.codec)
                val suffix = if (sub.streamId > 0L) "sub_${sub.streamId}" else "sub_${sub.codec.ifBlank { "track" }}_$idx"
                val subTarget = resolveSafeSiblingPath(normalizedDir, downloadId, suffix, ext)
                val newSub = !fileSystem.exists(subTarget)
                val writtenBytes = downloadBoundedSiblingFile(
                    url = safeSubUrl,
                    targetPath = subTarget,
                    maxBytes = effectiveCap,
                    fileSystem = fileSystem,
                    openStreamFn = openStreamFn,
                    networkAllowed = networkAllowed,
                    userAgent = userAgent,
                    headers = scopedHeaders,
                    allowPrivateLan = isLan && isSameTrustedOrigin,
                )
                if (writtenBytes > 0L) {
                    if (newSub) onFileCreated(subTarget)
                    if (remainingBudget != Long.MAX_VALUE) {
                        remainingBudget = (remainingBudget - writtenBytes).coerceAtLeast(0L)
                    }
                    sub.copy(
                        url = subTarget.toString(),
                        localFileName = subTarget.name,
                        acquisitionState = OfflineSubtitleSidecar.STATE_ACQUIRED,
                    )
                } else {
                    failedSidecar()
                }
            }
        }
        val updatedSidecarsJson = if (updatedSidecars.isEmpty()) {
            sanitizeSubtitleSidecarsJson(entry.subtitleSidecarsJson)
        } else {
            OfflineSidecarCodec.encode(updatedSidecars)
        }

        var updatedPosterUrl = entry.posterUrl
        val candidatePoster = posterSourceUrl?.trim()
            ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            ?: entry.posterUrl.trim()
                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        if (candidatePoster != null) {
            val parsed = candidatePoster.toParsedHttpUrlOrNull()
            val isLan = parsed != null && (
                StreamUrlResolver.isPrivateLanHostString(parsed.host) ||
                    LanHostAddressPolicy.isAllowedLanHostString(parsed.host)
                )
            val isSameTrustedOrigin = parsed != null &&
                effectiveTrustedOrigin != null &&
                isStrictSameOrigin(candidatePoster, effectiveTrustedOrigin)
            val effectiveCap = minOf(MAX_POSTER_BYTES, remainingBudget)
            if (parsed != null &&
                effectiveCap > 0L &&
                StreamUrlResolver.isSafeHttpUrl(candidatePoster) &&
                (!isLan || (allowPrivateLan && isSameTrustedOrigin))
            ) {
                val scopedHeaders = filterAuthHeadersForOrigin(candidatePoster, effectiveTrustedOrigin, authHeaders)
                val safePosterUrl = if (isSameTrustedOrigin) {
                    candidatePoster
                } else {
                    stripAuthFromUrl(candidatePoster)
                }
                val posterTarget = resolveSafeSiblingPath(normalizedDir, downloadId, "poster", "jpg")
                val newPoster = !fileSystem.exists(posterTarget)
                val writtenPoster = downloadBoundedSiblingFile(
                    url = safePosterUrl,
                    targetPath = posterTarget,
                    maxBytes = effectiveCap,
                    fileSystem = fileSystem,
                    openStreamFn = openStreamFn,
                    networkAllowed = networkAllowed,
                    userAgent = userAgent,
                    headers = scopedHeaders,
                    allowPrivateLan = isLan && isSameTrustedOrigin,
                )
                if (writtenPoster > 0L) {
                    if (newPoster) onFileCreated(posterTarget)
                    updatedPosterUrl = posterTarget.toString()
                }
            }
        }
        return updatedSidecarsJson to updatedPosterUrl
    }

    suspend fun downloadPlexSidecarsAndPoster(
        downloadId: String,
        entry: VodDownloadEntity,
        downloadsDir: Path,
        fileSystem: FileSystem,
        openStreamFn: suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse,
        userAgent: String,
        authHeaders: Map<String, String>,
        allowPrivateLan: Boolean,
        posterSourceUrl: String? = null,
        trustedOriginUrl: String? = null,
        remainingQuotaBytes: Long = Long.MAX_VALUE,
        networkAllowed: () -> Boolean = { true },
        onFileCreated: (Path) -> Unit = {},
    ): Pair<String, String> = downloadSidecarsAndPoster(
        downloadId = downloadId,
        entry = entry,
        downloadsDir = downloadsDir,
        fileSystem = fileSystem,
        openStreamFn = openStreamFn,
        userAgent = userAgent,
        authHeaders = authHeaders,
        allowPrivateLan = allowPrivateLan,
        posterSourceUrl = posterSourceUrl,
        trustedOriginUrl = trustedOriginUrl,
        remainingQuotaBytes = remainingQuotaBytes,
        networkAllowed = networkAllowed,
        onFileCreated = onFileCreated,
    )

    fun normalizePlexSubtitleDownloadUrl(rawUrl: String, codec: String): String {
        if ("/library/streams/" !in rawUrl) return rawUrl
        val out = StringBuilder(rawUrl)
        if ("encoding=" !in rawUrl) {
            out.append(if ('?' in out) "&" else "?").append("encoding=utf-8")
        }
        if (codec.trim().equals("smi", ignoreCase = true) && "format=" !in rawUrl) {
            out.append(if ('?' in out) "&" else "?").append("format=srt")
        }
        return out.toString()
    }

    fun subtitleExtensionForCodec(codec: String): String = when (codec.trim().lowercase()) {
        "smi", "srt", "subrip" -> "srt"
        "ass" -> "ass"
        "ssa" -> "ssa"
        "vtt", "webvtt" -> "vtt"
        "pgs", "hdmv_pgs_subtitle" -> "sup"
        "dvd_subtitle", "vobsub" -> "sub"
        else -> codec.trim().lowercase().filter { it.isLetterOrDigit() }.take(8).ifBlank { "srt" }
    }

    private suspend fun downloadBoundedSiblingFile(
        url: String,
        targetPath: Path,
        maxBytes: Long,
        fileSystem: FileSystem,
        openStreamFn: suspend (url: String, userAgent: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> HttpBufferedResponse,
        userAgent: String,
        headers: Map<String, String>,
        allowPrivateLan: Boolean,
        networkAllowed: () -> Boolean,
    ): Long {
        if (maxBytes <= 0L || !networkAllowed()) return -1L
        val partPath = "${targetPath}.part".toPath()
        var promoted = false
        return try {
            openStreamFn(url, userAgent, headers, allowPrivateLan).useCancellableResponse use@{ resp ->
                if (resp.code !in 200..299) return@use -1L
                if (resp.contentLength > maxBytes) return@use -1L
                val ct = resp.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                if ("json" in ct || "html" in ct) return@use -1L
                var written = 0L
                val scratch = Buffer()
                val sink = fileSystem.sink(partPath).buffer()
                try {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (!networkAllowed()) return@use -1L
                        val read = resp.source.read(scratch, CHUNK_BYTES)
                        if (read < 0L) break
                        if (read > 0L) {
                            if (written + read > maxBytes) {
                                scratch.clear()
                                return@use -1L
                            }
                            sink.write(scratch, read)
                            written += read
                        }
                    }
                    sink.flush()
                } finally {
                    runCatching { sink.close() }
                }
                if (written <= 0L) {
                    return@use -1L
                }
                safeAtomicMove(fileSystem, partPath, targetPath)
                promoted = true
                written
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            -1L
        } finally {
            if (!promoted) {
                runCatching { fileSystem.delete(partPath, mustExist = false) }
            }
        }
    }
}
