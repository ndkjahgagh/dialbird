package com.dialbird.app.vod

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.ingest.HttpBufferedResponse
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.jellyfin.JellyfinExternalSubtitle
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMarker
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.Path

/**
 * Backward-compatible metadata envelope stored inside existing Room v10
 * [com.dialbird.app.data.db.VodDownloadEntity.markersJson] without mutating the SQLite schema.
 * Legacy rows containing a JSON array `[...]` decode with `ratingKnown = false`.
 */
@Serializable
data class OfflineDownloadMetadataEnvelope(
    val v: Int = CURRENT_VERSION,
    val markers: List<PlexMarker> = emptyList(),
    val contentRating: String = "",
    val ratingKnown: Boolean = true,
    val serverIdentity: String = "",
    val userIdentity: String = "",
    /** The IPTV provider's own adult flag, which can be set on titles in ordinary categories. */
    val isAdult: Boolean = false,
    val plexVersionKey: String = "",
    /** Verified Jellyfin provider server ID (P03/P04) decoupled from mutable LAN/WAN URLs. */
    val jellyfinServerId: String = "",
    /** True when one or more mandatory offline subtitle sidecars failed to download before disconnect (P04). */
    val hasFailedMandatorySidecars: Boolean = false,
    /** Count of subtitle sidecars whose acquisition failed or went missing (P04). */
    val failedSidecarCount: Int = 0,
) {
    companion object {
        const val CURRENT_VERSION: Int = 1
    }
}

/**
 * Provider-independent offline subtitle sidecar record stored in [com.dialbird.app.data.db.VodDownloadEntity.subtitleSidecarsJson].
 * Field names match [PlexExternalSubtitle] so existing Plex serialized rows and legacy decoders remain 100% compatible.
 * Once acquired, durable local identity relies on [localFileName] (plus [streamId]/[language]/[role]) rather than signed delivery URLs.
 */
@Serializable
data class OfflineSubtitleSidecar(
    val streamId: Long = 0L,
    val language: String = "",
    val languageCode: String = "",
    val displayTitle: String = "",
    val codec: String = "",
    val url: String = "",
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isHearingImpaired: Boolean = false,
    val role: String = "",
    val acquisitionState: String = STATE_PENDING,
    val isMandatory: Boolean = false,
    val localFileName: String = "",
    val mimeType: String = "",
    val providerKind: String = "",
    val unavailableReason: String = "",
    val isUserSelected: Boolean = false,
) {
    val isAcquired: Boolean get() = acquisitionState == STATE_ACQUIRED
    val isFailed: Boolean get() = acquisitionState == STATE_FAILED || acquisitionState == STATE_MISSING
    val isUnavailableForDownload: Boolean get() = unavailableReason.isNotBlank() && !isAcquired

    fun toPlexExternalSubtitle(): PlexExternalSubtitle = PlexExternalSubtitle(
        streamId = streamId,
        language = language,
        languageCode = languageCode,
        displayTitle = displayTitle,
        codec = codec,
        url = url,
        isDefault = isDefault,
        isForced = isForced,
        isHearingImpaired = isHearingImpaired,
    )

    companion object {
        const val STATE_PENDING = "PENDING"
        const val STATE_ACQUIRED = "ACQUIRED"
        const val STATE_FAILED = "FAILED"
        const val STATE_MISSING = "MISSING"

        const val ROLE_REGULAR = "regular"
        const val ROLE_FORCED = "forced"
        const val ROLE_SDH = "sdh"
        const val ROLE_DEFAULT = "default"
    }
}

enum class OfflineSubtitleReadiness {
    /** All mandatory (forced or explicitly selected) subtitles are locally acquired (or none required). */
    READY,
    /** At least one mandatory subtitle is still pending download. */
    PENDING_MANDATORY,
    /** At least one mandatory subtitle failed or lacked a download URL. */
    INCOMPLETE_MANDATORY,
}

fun JellyfinExternalSubtitle.toOfflineSidecar(
    isMandatory: Boolean = isForced,
    isUserSelected: Boolean = false,
): OfflineSubtitleSidecar {
    val cleanLang = language.trim()
    val cleanTitle = displayTitle.trim()
    val isSdh = cleanTitle.contains("sdh", ignoreCase = true) ||
        cleanTitle.contains("hearing", ignoreCase = true) ||
        cleanTitle.contains("closed caption", ignoreCase = true)
    val resolvedRole = when {
        isForced -> OfflineSubtitleSidecar.ROLE_FORCED
        isSdh -> OfflineSubtitleSidecar.ROLE_SDH
        isDefault -> OfflineSubtitleSidecar.ROLE_DEFAULT
        else -> OfflineSubtitleSidecar.ROLE_REGULAR
    }
    val strippedUrl = OfflineSidecarFetcher.stripAuthFromUrl(deliveryUrl)
    val available = isAvailableForDownload && strippedUrl.isNotBlank()
    val initialState = if (available) {
        OfflineSubtitleSidecar.STATE_PENDING
    } else {
        OfflineSubtitleSidecar.STATE_MISSING
    }
    val reason = if (available) {
        ""
    } else {
        unavailableReason.trim().ifBlank { "missing_delivery_url" }
    }
    return OfflineSubtitleSidecar(
        streamId = index.toLong(),
        language = cleanLang,
        languageCode = cleanLang.lowercase(),
        displayTitle = cleanTitle.ifBlank { cleanLang.ifBlank { codec.uppercase() } },
        codec = codec.trim().lowercase(),
        url = strippedUrl,
        isDefault = isDefault,
        isForced = isForced,
        isHearingImpaired = isSdh,
        role = resolvedRole,
        acquisitionState = initialState,
        isMandatory = isMandatory || isForced || isUserSelected,
        localFileName = "",
        mimeType = mimeType.trim(),
        providerKind = "jellyfin",
        unavailableReason = reason,
        isUserSelected = isUserSelected,
    )
}

fun PlexExternalSubtitle.toOfflineSidecar(
    isMandatory: Boolean = isForced,
): OfflineSubtitleSidecar {
    val resolvedRole = when {
        isForced -> OfflineSubtitleSidecar.ROLE_FORCED
        isHearingImpaired -> OfflineSubtitleSidecar.ROLE_SDH
        isDefault -> OfflineSubtitleSidecar.ROLE_DEFAULT
        else -> OfflineSubtitleSidecar.ROLE_REGULAR
    }
    val trimmedUrl = url.trim()
    val isRemote = trimmedUrl.startsWith("http://", ignoreCase = true) ||
        trimmedUrl.startsWith("https://", ignoreCase = true)
    val isLocalSafe = OfflineSidecarCodec.isSafeLocalSidecarRef(trimmedUrl, "")
    val localName = if (!isRemote && isLocalSafe) {
        trimmedUrl.substringAfterLast('/').substringAfterLast('\\')
    } else {
        ""
    }
    val initialState = when {
        isLocalSafe -> OfflineSubtitleSidecar.STATE_ACQUIRED
        !isRemote && trimmedUrl.isNotEmpty() -> OfflineSubtitleSidecar.STATE_MISSING
        else -> OfflineSubtitleSidecar.STATE_PENDING
    }
    val initialReason = if (!isRemote && trimmedUrl.isNotEmpty() && !isLocalSafe) {
        "invalid_sidecar_url"
    } else {
        ""
    }
    return OfflineSubtitleSidecar(
        streamId = streamId,
        language = language,
        languageCode = languageCode,
        displayTitle = displayTitle,
        codec = codec,
        url = if (isRemote) OfflineSidecarFetcher.stripAuthFromUrl(trimmedUrl) else trimmedUrl,
        isDefault = isDefault,
        isForced = isForced,
        isHearingImpaired = isHearingImpaired,
        role = resolvedRole,
        acquisitionState = initialState,
        isMandatory = isMandatory,
        localFileName = localName,
        providerKind = "plex",
        unavailableReason = initialReason,
    )
}

fun JellyfinMediaSegment.toOfflineMarker(): PlexMarker {
    val markerType = when (type) {
        MediaSegmentType.INTRO -> "intro"
        MediaSegmentType.OUTRO -> "credits"
        MediaSegmentType.COMMERCIAL -> "commercial"
        MediaSegmentType.PREVIEW -> "preview"
        MediaSegmentType.RECAP -> "recap"
        MediaSegmentType.UNKNOWN -> "unknown"
    }
    val safeStart = startMs.coerceAtLeast(0L)
    val safeEnd = endMs.coerceAtLeast(safeStart)
    return PlexMarker(
        id = id.hashCode().toLong() and 0x7FFF_FFFFL,
        type = markerType,
        startTimeOffsetMs = safeStart,
        endTimeOffsetMs = safeEnd,
        final = type == MediaSegmentType.OUTRO,
    )
}

object OfflineSidecarCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val NON_HTTP_SCHEME_RE = Regex("""^[A-Za-z][A-Za-z0-9+.\-]{1,}:""")

    internal fun hasTraversalOrControl(raw: String): Boolean {
        if (raw.any { it == '\u0000' || it.code < 0x20 || it == '\u007F' }) return true
        return raw.split('/', '\\').any { it == ".." }
    }

    internal fun isSafeLocalBasename(name: String): Boolean {
        if (name.isBlank() || name == "." || name == "..") return false
        return name.none {
            it == '/' || it == '\\' || it == ':' || it == '\u0000' || it.code < 0x20 || it == '\u007F'
        }
    }

    private fun isHttpUrl(raw: String): Boolean =
        raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)

    private fun hasNonHttpScheme(raw: String): Boolean =
        !isHttpUrl(raw) && NON_HTTP_SCHEME_RE.containsMatchIn(raw)

    /**
     * Returns true only when a sidecar URL/filename refers to a safe local sidecar file without
     * traversal (`..`), control chars, non-HTTP URI schemes (`ftp://`, `file://`, `content://`),
     * or bare relative server paths (e.g. `/subs/4.srt`) lacking a verified [localFileName] (P04).
     */
    internal fun isSafeLocalSidecarRef(cleanUrl: String, localFileName: String): Boolean {
        if (cleanUrl.isEmpty()) return false
        if (isHttpUrl(cleanUrl) || hasNonHttpScheme(cleanUrl)) return false
        if (hasTraversalOrControl(cleanUrl) || hasTraversalOrControl(localFileName)) return false
        if (isSafeLocalBasename(cleanUrl)) return true
        return isSafeLocalBasename(localFileName) &&
            !cleanUrl.startsWith("./") &&
            !cleanUrl.startsWith("../")
    }

    fun decode(rawJson: String?): List<OfflineSubtitleSidecar> {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
        val decoded = runCatching {
            json.decodeFromString<List<OfflineSubtitleSidecar>>(trimmed)
        }.getOrNull() ?: return emptyList()
        return decoded.map { sub ->
            val cleanUrl = sub.url.trim()
            val cleanLocal = sub.localFileName.trim()
            val isRemote = isHttpUrl(cleanUrl)
            val isInvalidNonRemote = cleanUrl.isNotEmpty() && !isRemote && !isSafeLocalSidecarRef(cleanUrl, cleanLocal)
            val isSafeLocal = !isRemote && cleanUrl.isNotEmpty() && isSafeLocalSidecarRef(cleanUrl, cleanLocal)
            val normalizedState = when {
                isInvalidNonRemote -> OfflineSubtitleSidecar.STATE_MISSING
                sub.acquisitionState.isBlank() -> when {
                    isSafeLocal -> OfflineSubtitleSidecar.STATE_ACQUIRED
                    sub.unavailableReason.isNotBlank() && cleanUrl.isEmpty() -> OfflineSubtitleSidecar.STATE_MISSING
                    else -> OfflineSubtitleSidecar.STATE_PENDING
                }
                // Legacy Plex records had no acquisitionState field (defaulted to PENDING) even after local rewrite.
                sub.acquisitionState == OfflineSubtitleSidecar.STATE_PENDING && isSafeLocal ->
                    OfflineSubtitleSidecar.STATE_ACQUIRED
                sub.acquisitionState == OfflineSubtitleSidecar.STATE_PENDING &&
                    sub.unavailableReason.isNotBlank() && cleanUrl.isEmpty() ->
                    OfflineSubtitleSidecar.STATE_MISSING
                sub.acquisitionState == OfflineSubtitleSidecar.STATE_ACQUIRED && !isSafeLocal ->
                    OfflineSubtitleSidecar.STATE_MISSING
                else -> sub.acquisitionState
            }
            val normalizedReason = if (isInvalidNonRemote && sub.unavailableReason.isBlank()) {
                "invalid_sidecar_url"
            } else {
                sub.unavailableReason
            }
            val normalizedLocalName = when {
                isInvalidNonRemote -> ""
                cleanLocal.isNotEmpty() && isSafeLocalBasename(cleanLocal) -> cleanLocal
                isSafeLocal -> cleanUrl.substringAfterLast('/').substringAfterLast('\\').takeIf(::isSafeLocalBasename).orEmpty()
                else -> ""
            }
            val normalizedRole = sub.role.ifBlank {
                when {
                    sub.isForced -> OfflineSubtitleSidecar.ROLE_FORCED
                    sub.isHearingImpaired -> OfflineSubtitleSidecar.ROLE_SDH
                    sub.isDefault -> OfflineSubtitleSidecar.ROLE_DEFAULT
                    else -> OfflineSubtitleSidecar.ROLE_REGULAR
                }
            }
            sub.copy(
                role = normalizedRole,
                acquisitionState = normalizedState,
                localFileName = normalizedLocalName,
                unavailableReason = normalizedReason,
            )
        }
    }

    fun encode(sidecars: List<OfflineSubtitleSidecar>): String =
        if (sidecars.isEmpty()) "[]" else runCatching { json.encodeToString(sidecars) }.getOrDefault("[]")

    fun encodeJellyfinSubtitles(
        subtitles: List<JellyfinExternalSubtitle>,
        mandatoryStreamIndices: Set<Int> = emptySet(),
        selectedStreamIndices: Set<Int> = emptySet(),
    ): String = encode(
        subtitles.map { sub ->
            val explicitlySelected = sub.index in selectedStreamIndices
            val mandatory = sub.isForced || explicitlySelected || sub.index in mandatoryStreamIndices
            sub.toOfflineSidecar(
                isMandatory = mandatory,
                isUserSelected = explicitlySelected,
            )
        },
    )

    fun encodeJellyfinMarkers(segments: List<JellyfinMediaSegment>): String =
        if (segments.isEmpty()) "[]" else runCatching {
            json.encodeToString(segments.map { it.toOfflineMarker() })
        }.getOrDefault("[]")

    fun acquiredSidecars(rawJson: String?): List<OfflineSubtitleSidecar> =
        decode(rawJson).filter { sub ->
            val u = sub.url.trim()
            sub.isAcquired && isSafeLocalSidecarRef(u, sub.localFileName.trim())
        }

    fun failedSidecars(rawJson: String?): List<OfflineSubtitleSidecar> =
        decode(rawJson).filter { it.isFailed }

    fun failedMandatorySidecars(rawJson: String?): List<OfflineSubtitleSidecar> =
        missingMandatorySubtitles(decode(rawJson))

    fun hasFailedMandatorySidecars(rawJson: String?): Boolean =
        failedMandatorySidecars(rawJson).isNotEmpty()

    /**
     * Evaluates offline subtitle readiness while separating mandatory tracks (forced or explicitly
     * user-selected) from optional default tracks (P04).
     */
    fun evaluateReadiness(sidecars: List<OfflineSubtitleSidecar>): OfflineSubtitleReadiness {
        val mandatory = sidecars.filter { it.isMandatory }
        if (mandatory.isEmpty()) return OfflineSubtitleReadiness.READY
        if (mandatory.any { it.isFailed || it.isUnavailableForDownload }) {
            return OfflineSubtitleReadiness.INCOMPLETE_MANDATORY
        }
        if (mandatory.any { !it.isAcquired }) {
            return OfflineSubtitleReadiness.PENDING_MANDATORY
        }
        return OfflineSubtitleReadiness.READY
    }

    fun missingMandatorySubtitles(sidecars: List<OfflineSubtitleSidecar>): List<OfflineSubtitleSidecar> =
        sidecars.filter { it.isMandatory && (it.isFailed || it.isUnavailableForDownload) }

    /**
     * Returns a user-visible warning when any mandatory (forced or explicitly selected) external
     * subtitle failed to download or lacked a delivery URL, or `null` when all mandatory tracks are
     * available/acquired. Optional default tracks never trigger this warning (P04).
     */
    fun missingMandatorySubtitleWarning(sidecars: List<OfflineSubtitleSidecar>): String? {
        val missing = missingMandatorySubtitles(sidecars)
        if (missing.isEmpty()) return null
        val labels = missing.map { sub ->
            val base = sub.displayTitle.ifBlank { sub.language.ifBlank { "Track ${sub.streamId}" } }
            val qualifier = when {
                sub.isForced && sub.isUserSelected -> "forced, selected"
                sub.isForced -> "forced"
                sub.isUserSelected -> "selected"
                else -> "required"
            }
            val reasonNote = when (sub.unavailableReason.trim()) {
                "missing_delivery_url" -> " — server provided no download URL"
                "unsafe_or_cross_origin_delivery_url" -> " — server download URL blocked"
                "unsupported_subtitle_codec" -> " — unsupported subtitle format"
                "invalid_sidecar_url" -> " — invalid subtitle reference"
                else -> ""
            }
            "$base ($qualifier)$reasonNote"
        }
        return if (labels.size == 1) {
            "Required offline subtitle unavailable: ${labels.single()}"
        } else {
            "Required offline subtitles unavailable (${labels.size}): ${labels.joinToString(", ")}"
        }
    }

    fun missingMandatorySubtitleWarning(rawJson: String?): String? =
        missingMandatorySubtitleWarning(decode(rawJson))
}

object OfflineDownloadMetadataCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    fun encode(
        markersJsonOrEmpty: String = "[]",
        markers: List<PlexMarker> = emptyList(),
        contentRating: String = "",
        ratingKnown: Boolean = true,
        serverIdentity: String = "",
        userIdentity: String = "",
        isAdult: Boolean = false,
        plexVersionKey: String = "",
        jellyfinServerId: String = "",
        hasFailedMandatorySidecars: Boolean = false,
        failedSidecarCount: Int = 0,
    ): String = encodeWithSerializer(
        markersJsonOrEmpty = markersJsonOrEmpty,
        markers = markers,
        contentRating = contentRating,
        ratingKnown = ratingKnown,
        serverIdentity = serverIdentity,
        userIdentity = userIdentity,
        isAdult = isAdult,
        plexVersionKey = plexVersionKey,
        jellyfinServerId = jellyfinServerId,
        hasFailedMandatorySidecars = hasFailedMandatorySidecars,
        failedSidecarCount = failedSidecarCount,
        serializer = { json.encodeToString(it) },
    )

    internal fun encodeWithSerializer(
        markersJsonOrEmpty: String = "[]",
        markers: List<PlexMarker> = emptyList(),
        contentRating: String = "",
        ratingKnown: Boolean = true,
        serverIdentity: String = "",
        userIdentity: String = "",
        isAdult: Boolean = false,
        plexVersionKey: String = "",
        jellyfinServerId: String = "",
        hasFailedMandatorySidecars: Boolean = false,
        failedSidecarCount: Int = 0,
        serializer: (OfflineDownloadMetadataEnvelope) -> String = { json.encodeToString(it) },
    ): String {
        val resolvedMarkers = if (markers.isNotEmpty()) {
            markers
        } else {
            decodeMarkers(markersJsonOrEmpty)
        }
        val envelope = OfflineDownloadMetadataEnvelope(
            v = OfflineDownloadMetadataEnvelope.CURRENT_VERSION,
            markers = resolvedMarkers,
            contentRating = contentRating.trim(),
            ratingKnown = ratingKnown,
            serverIdentity = serverIdentity.trim(),
            userIdentity = userIdentity.trim(),
            isAdult = isAdult,
            plexVersionKey = plexVersionKey,
            jellyfinServerId = jellyfinServerId.trim(),
            hasFailedMandatorySidecars = hasFailedMandatorySidecars,
            failedSidecarCount = failedSidecarCount.coerceAtLeast(0),
        )
        // Fail closed on serialization failure rather than silently wiping ratings/identity to "[]".
        return serializer(envelope)
    }

    fun decode(rawJson: String?): OfflineDownloadMetadataEnvelope {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == "[]") {
            return OfflineDownloadMetadataEnvelope(
                v = 0,
                markers = emptyList(),
                contentRating = "",
                ratingKnown = false,
            )
        }
        if (trimmed.startsWith("{")) {
            return runCatching {
                json.decodeFromString<OfflineDownloadMetadataEnvelope>(trimmed)
            }.getOrElse {
                OfflineDownloadMetadataEnvelope(v = 0, ratingKnown = false)
            }
        }
        val legacyMarkers = runCatching {
            json.decodeFromString<List<PlexMarker>>(trimmed)
        }.getOrDefault(emptyList())
        return OfflineDownloadMetadataEnvelope(
            v = 0,
            markers = legacyMarkers,
            contentRating = "",
            ratingKnown = false,
        )
    }

    /** [rawJson] with the provider's adult flag set and everything else kept. */
    fun withAdultFlag(rawJson: String?): String = decode(rawJson).let {
        encode(
            markers = it.markers,
            contentRating = it.contentRating,
            ratingKnown = it.ratingKnown,
            serverIdentity = it.serverIdentity,
            userIdentity = it.userIdentity,
            isAdult = true,
            plexVersionKey = it.plexVersionKey,
            jellyfinServerId = it.jellyfinServerId,
            hasFailedMandatorySidecars = it.hasFailedMandatorySidecars,
            failedSidecarCount = it.failedSidecarCount,
        )
    }

    /** [rawJson] with offline subtitle sidecar failure telemetry updated and all other fields preserved. */
    fun withSidecarStatus(
        rawJson: String?,
        hasFailedMandatorySidecars: Boolean,
        failedSidecarCount: Int,
    ): String {
        val trimmed = rawJson?.trim().orEmpty()
        // Never wipe markers, identities, or adult flags when an existing JSON object fails to decode.
        if (trimmed.startsWith("{")) {
            val parsed = runCatching { json.decodeFromString<OfflineDownloadMetadataEnvelope>(trimmed) }.getOrNull()
                ?: return rawJson.orEmpty()
            return encode(
                markers = parsed.markers,
                contentRating = parsed.contentRating,
                ratingKnown = parsed.ratingKnown,
                serverIdentity = parsed.serverIdentity,
                userIdentity = parsed.userIdentity,
                isAdult = parsed.isAdult,
                plexVersionKey = parsed.plexVersionKey,
                jellyfinServerId = parsed.jellyfinServerId,
                hasFailedMandatorySidecars = hasFailedMandatorySidecars,
                failedSidecarCount = failedSidecarCount.coerceAtLeast(0),
            )
        }
        return decode(rawJson).let {
            encode(
                markers = it.markers,
                contentRating = it.contentRating,
                ratingKnown = it.ratingKnown,
                serverIdentity = it.serverIdentity,
                userIdentity = it.userIdentity,
                isAdult = it.isAdult,
                plexVersionKey = it.plexVersionKey,
                jellyfinServerId = it.jellyfinServerId,
                hasFailedMandatorySidecars = hasFailedMandatorySidecars,
                failedSidecarCount = failedSidecarCount.coerceAtLeast(0),
            )
        }
    }

    fun decodeMarkers(rawJson: String?): List<PlexMarker> = decode(rawJson).markers

    fun canonicalizeServerUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return ""
        return parsed.newBuilder()
            .host(parsed.host.trimEnd('.'))
            .username("")
            .password("")
            .query(null)
            .fragment(null)
            .build().toString().trimEnd('/')
    }
}

/**
 * Process-wide per-download mutex, active-transfer control, and concurrent-quota coordinator
 * preventing foreground UI controllers and WorkManager background sync workers (`A06`) from
 * colliding on the same download artifacts or split-braining pause/cancel controls.
 */
object ConcurrentDownloadCoordinator {
    private class ActiveClaim(
        var ownerJob: Job? = null,
        val childLock: Mutex = Mutex(),
        var active: Boolean = true,
    )

    private class ClaimedKeysContext(
        val claims: Map<String, ActiveClaim>,
    ) : AbstractCoroutineContextElement(ClaimedKeysContext) {
        companion object Key : CoroutineContext.Key<ClaimedKeysContext>
    }

    private class MutexEntry(
        val mutex: Mutex = Mutex(),
        var waiters: Int = 0,
    )

    private class TransferControlState(
        var activeJob: Job? = null,
        var activeResponse: HttpBufferedResponse? = null,
        var pauseRequested: Boolean = false,
        var cancelRequested: Boolean = false,
        var pendingPauseCallers: Int = 0,
        var pendingCancelCallers: Int = 0,
        var controlEpoch: Long = 0L,
    )

    private class QuotaTransferEntry(
        val paths: Set<Path>,
        var currentBytes: Long,
    )

    private class QuotaDirState(
        var generation: Long = 0L,
        val transfers: HashMap<String, QuotaTransferEntry> = HashMap(),
    )

    internal sealed class TransferRegistration {
        data object Registered : TransferRegistration()
        data class AlreadyActive(val existingJob: Job) : TransferRegistration()
        data class Preempted(val cancelled: Boolean) : TransferRegistration()
    }

    internal data class ControlSignalHandle(
        val jobToCancel: Job?,
        val responseToClose: HttpBufferedResponse?,
        val epoch: Long,
    )

    internal data class QuotaDirSnapshot(
        val generation: Long,
        val allActivePaths: Set<Path>,
        val otherActiveBytes: Long,
    )

    private const val MAX_DESCENDANT_TRAVERSAL = 128
    private const val MAX_CONTROL_EPOCH_HISTORY = 512

    private val mapLock = SynchronizedObject()
    private val entries = HashMap<String, MutexEntry>()

    private val transferLock = SynchronizedObject()
    private val activeTransfers = HashMap<String, TransferControlState>()
    private val lastControlEpochByKey = BoundedLruCache<String, Long>(64, MAX_CONTROL_EPOCH_HISTORY)
    private val lastControlWasCancelByKey = BoundedLruCache<String, Boolean>(64, MAX_CONTROL_EPOCH_HISTORY)
    private var globalControlEpoch: Long = 0L

    private val quotaLock = SynchronizedObject()
    private val quotaDirs = HashMap<String, QuotaDirState>()

    suspend fun <T> withClaim(key: String, block: suspend () -> T): T {
        val held = currentCoroutineContext()[ClaimedKeysContext]?.claims.orEmpty()
        val existingClaim = held[key]
        if (existingClaim != null) {
            val curJob = currentCoroutineContext()[Job]
            val (stillActive, ownerJob) = synchronized(mapLock) {
                existingClaim.active to existingClaim.ownerJob
            }
            if (stillActive) {
                // Direct same-coroutine reentrancy: exact same Job instance.
                if (curJob != null && curJob === ownerJob) {
                    return block()
                }
                // Structured child coroutine (e.g. withContext(ioDispatcher), or sibling async/launch
                // children inside the active claim): serialize on childLock so concurrent child
                // coroutines cannot bypass mutual exclusion, while structured dispatcher switches
                // never deadlock. External/escaped scopes (non-descendants) fall through to entry.mutex.
                val isStructuredChild = when {
                    ownerJob != null && curJob != null -> isDescendantJob(ownerJob, curJob)
                    ownerJob == null && curJob == null -> true
                    else -> false
                }
                if (isStructuredChild) {
                    var ran = false
                    var nestedResult: T? = null
                    existingClaim.childLock.withLock {
                        val activeUnderLock = synchronized(mapLock) { existingClaim.active }
                        if (activeUnderLock) {
                            val nestedClaim = ActiveClaim()
                            try {
                                nestedResult = withContext(ClaimedKeysContext(held + (key to nestedClaim))) {
                                    synchronized(mapLock) {
                                        nestedClaim.ownerJob = currentCoroutineContext()[Job]
                                    }
                                    block()
                                }
                                ran = true
                            } finally {
                                synchronized(mapLock) { nestedClaim.active = false }
                                withContext(NonCancellable) {
                                    nestedClaim.childLock.withLock {}
                                }
                            }
                        }
                    }
                    if (ran) {
                        @Suppress("UNCHECKED_CAST")
                        return nestedResult as T
                    }
                }
            }
        }

        val entry = synchronized(mapLock) {
            val e = entries.getOrPut(key) { MutexEntry() }
            e.waiters++
            e
        }
        return try {
            entry.mutex.withLock {
                val claim = ActiveClaim()
                try {
                    withContext(ClaimedKeysContext(held + (key to claim))) {
                        synchronized(mapLock) {
                            claim.ownerJob = currentCoroutineContext()[Job]
                        }
                        block()
                    }
                } finally {
                    synchronized(mapLock) { claim.active = false }
                    withContext(NonCancellable) {
                        claim.childLock.withLock {}
                    }
                }
            }
        } finally {
            synchronized(mapLock) {
                entry.waiters--
                if (entry.waiters <= 0 && entries[key] === entry) {
                    entries.remove(key)
                }
            }
        }
    }

    /** True while a coroutine in this process owns [key], so its row is not a leftover from process death. */
    internal fun isClaimed(key: String): Boolean = synchronized(mapLock) {
        entries[key]?.mutex?.isLocked == true
    }

    private fun isDescendantJob(ancestor: Job, candidate: Job): Boolean {
        if (ancestor === candidate) return true
        val queue = ArrayDeque<Job>()
        queue.addLast(ancestor)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_DESCENDANT_TRAVERSAL) {
            val current = queue.removeFirst()
            visited++
            for (child in current.children) {
                if (child === candidate) return true
                queue.addLast(child)
            }
        }
        return false
    }

    internal fun currentControlEpoch(key: String): Long = synchronized(transferLock) {
        activeTransfers[key]?.controlEpoch ?: lastControlEpochByKey[key] ?: 0L
    }

    internal fun tryRegisterActiveTransfer(
        key: String,
        job: Job?,
        startEpoch: Long,
    ): TransferRegistration = synchronized(transferLock) {
        val state = activeTransfers[key]
        val latestEpoch = state?.controlEpoch ?: lastControlEpochByKey[key] ?: 0L
        val curJob = state?.activeJob
        if (curJob != null && curJob !== job && !curJob.isCompleted) {
            return@synchronized TransferRegistration.AlreadyActive(curJob)
        }
        if (state?.cancelRequested == true || (latestEpoch != startEpoch && lastControlWasCancelByKey[key] == true)) {
            return@synchronized TransferRegistration.Preempted(cancelled = true)
        }
        if (state?.pauseRequested == true || latestEpoch != startEpoch) {
            return@synchronized TransferRegistration.Preempted(cancelled = false)
        }
        val target = state ?: TransferControlState(controlEpoch = latestEpoch).also {
            activeTransfers[key] = it
        }
        target.activeJob = job
        TransferRegistration.Registered
    }

    internal fun attachActiveResponse(key: String, response: HttpBufferedResponse): Boolean =
        synchronized(transferLock) {
            val state = activeTransfers[key]
            if (state == null || state.pauseRequested || state.cancelRequested) {
                false
            } else {
                state.activeResponse = response
                true
            }
        }

    internal fun detachActiveResponseIfSame(key: String, response: HttpBufferedResponse) {
        synchronized(transferLock) {
            val state = activeTransfers[key] ?: return@synchronized
            if (state.activeResponse === response) {
                state.activeResponse = null
            }
        }
    }

    internal fun unregisterActiveTransfer(key: String, job: Job?) {
        synchronized(transferLock) {
            val state = activeTransfers[key] ?: return@synchronized
            if (state.activeJob === job) {
                state.activeJob = null
                state.activeResponse = null
                state.pauseRequested = state.pendingPauseCallers > 0
                state.cancelRequested = state.pendingCancelCallers > 0
                pruneTransferStateLocked(key, state)
            }
        }
    }

    internal fun requestPause(key: String): ControlSignalHandle = synchronized(transferLock) {
        val nextEpoch = ++globalControlEpoch
        lastControlEpochByKey[key] = nextEpoch
        val state = activeTransfers.getOrPut(key) { TransferControlState(controlEpoch = nextEpoch) }
        state.controlEpoch = nextEpoch
        state.pauseRequested = true
        state.pendingPauseCallers++
        if (!state.cancelRequested) {
            lastControlWasCancelByKey[key] = false
        }
        val resp = state.activeResponse
        state.activeResponse = null
        ControlSignalHandle(
            jobToCancel = state.activeJob,
            responseToClose = resp,
            epoch = nextEpoch,
        )
    }

    internal fun finishPauseRequest(key: String) {
        synchronized(transferLock) {
            val state = activeTransfers[key] ?: return@synchronized
            if (state.pendingPauseCallers > 0) {
                state.pendingPauseCallers--
            }
            if (state.activeJob == null && state.pendingPauseCallers == 0) {
                state.pauseRequested = false
                pruneTransferStateLocked(key, state)
            }
        }
    }

    internal fun requestCancel(key: String): ControlSignalHandle = synchronized(transferLock) {
        val nextEpoch = ++globalControlEpoch
        lastControlEpochByKey[key] = nextEpoch
        lastControlWasCancelByKey[key] = true
        val state = activeTransfers.getOrPut(key) { TransferControlState(controlEpoch = nextEpoch) }
        state.controlEpoch = nextEpoch
        state.cancelRequested = true
        state.pendingCancelCallers++
        val resp = state.activeResponse
        state.activeResponse = null
        ControlSignalHandle(
            jobToCancel = state.activeJob,
            responseToClose = resp,
            epoch = nextEpoch,
        )
    }

    internal fun finishCancelRequest(key: String) {
        synchronized(transferLock) {
            val state = activeTransfers[key] ?: return@synchronized
            if (state.pendingCancelCallers > 0) {
                state.pendingCancelCallers--
            }
            if (state.activeJob == null && state.pendingCancelCallers == 0) {
                state.cancelRequested = false
                pruneTransferStateLocked(key, state)
            }
        }
    }

    internal fun detachActiveResponseForPreemption(key: String): HttpBufferedResponse? =
        synchronized(transferLock) {
            val state = activeTransfers[key] ?: return@synchronized null
            if (state.activeJob == null) return@synchronized null
            val nextEpoch = ++globalControlEpoch
            lastControlEpochByKey[key] = nextEpoch
            if (!state.cancelRequested) {
                lastControlWasCancelByKey[key] = false
            }
            state.controlEpoch = nextEpoch
            state.pauseRequested = true
            val resp = state.activeResponse
            state.activeResponse = null
            resp
        }

    internal fun isPauseRequested(key: String): Boolean = synchronized(transferLock) {
        activeTransfers[key]?.pauseRequested == true
    }

    internal fun isCancelRequested(key: String): Boolean = synchronized(transferLock) {
        activeTransfers[key]?.cancelRequested == true
    }

    internal fun isPauseOrCancelRequested(key: String): Boolean = synchronized(transferLock) {
        val state = activeTransfers[key]
        state != null && (state.pauseRequested || state.cancelRequested)
    }

    private fun pruneTransferStateLocked(key: String, state: TransferControlState) {
        if (state.activeJob == null &&
            state.activeResponse == null &&
            !state.pauseRequested &&
            !state.cancelRequested &&
            state.pendingPauseCallers <= 0 &&
            state.pendingCancelCallers <= 0
        ) {
            activeTransfers.remove(key)
        }
    }

    internal fun hasActiveTransfer(key: String): Boolean = synchronized(transferLock) {
        activeTransfers[key]?.activeJob?.isActive == true
    }

    internal fun registerActiveQuotaPaths(
        dirKey: String,
        transferKey: String,
        paths: Set<Path>,
        initialBytes: Long,
    ) {
        synchronized(quotaLock) {
            val dirState = quotaDirs.getOrPut(dirKey) { QuotaDirState() }
            dirState.transfers[transferKey] = QuotaTransferEntry(
                paths = paths.mapTo(HashSet()) { it.normalized() },
                currentBytes = initialBytes.coerceAtLeast(0L),
            )
            dirState.generation++
        }
    }

    internal fun updateActiveQuotaBytes(
        dirKey: String,
        transferKey: String,
        currentBytes: Long,
    ) {
        synchronized(quotaLock) {
            quotaDirs[dirKey]?.transfers?.get(transferKey)?.currentBytes = currentBytes.coerceAtLeast(0L)
        }
    }

    internal fun unregisterActiveQuota(dirKey: String, transferKey: String) {
        synchronized(quotaLock) {
            val dirState = quotaDirs[dirKey] ?: return@synchronized
            if (dirState.transfers.remove(transferKey) != null) {
                dirState.generation++
            }
            if (dirState.transfers.isEmpty()) {
                quotaDirs.remove(dirKey)
            }
        }
    }

    internal fun quotaDirGeneration(dirKey: String): Long = synchronized(quotaLock) {
        quotaDirs[dirKey]?.generation ?: 0L
    }

    internal fun quotaDirSnapshot(dirKey: String, excludeTransferKey: String): QuotaDirSnapshot =
        synchronized(quotaLock) {
            val dirState = quotaDirs[dirKey]
                ?: return@synchronized QuotaDirSnapshot(0L, emptySet(), 0L)
            val allPaths = HashSet<Path>()
            var otherBytes = 0L
            for ((tKey, entry) in dirState.transfers) {
                allPaths.addAll(entry.paths)
                if (tKey != excludeTransferKey) {
                    otherBytes += entry.currentBytes.coerceAtLeast(0L)
                }
            }
            QuotaDirSnapshot(
                generation = dirState.generation,
                allActivePaths = allPaths,
                otherActiveBytes = otherBytes,
            )
        }

    internal fun otherActiveBytes(dirKey: String, excludeTransferKey: String): Long =
        synchronized(quotaLock) {
            val dirState = quotaDirs[dirKey] ?: return@synchronized 0L
            var sum = 0L
            for ((tKey, entry) in dirState.transfers) {
                if (tKey != excludeTransferKey) {
                    sum += entry.currentBytes.coerceAtLeast(0L)
                }
            }
            sum
        }
}
