package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.vm.core.DvrScheduleErrorReason
import java.util.Locale

/**
 * Security policy for paired LAN Companion `streamUrl` fallback URLs (`VP0-03`).
 *
 * Enforces defense-in-depth at both schedule time (`CompanionScheduleHandler`) and capture time
 * (`DvrStreamRequestResolver` / `WindowsDvrExecutor`):
 * 1. Rejects unknown or disabled `PlaylistSourceEntity` (`sourceRow == null` or `!sourceRow.enabled`).
 * 2. Requires the fallback `streamUrl` to pass HTTP(S) safety checks and strictly match the
 *    normalized origin (`scheme + host + port`) configured on that enabled `PlaylistSourceEntity`.
 * 3. Derives `allowPrivateLan` strictly from the enabled source's configured private-LAN policy
 *    ([StreamUrlResolver.isSourceConfiguredOnPrivateLan] / [SourceType.HDHOMERUN]), NEVER from
 *    the client-supplied URL host string.
 */
internal object CompanionStreamFallbackPolicy {

    data class NormalizedOrigin(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    sealed class ValidationResult {
        data class Allowed(
            val url: String,
            val sourceId: String,
            val allowPrivateLan: Boolean,
        ) : ValidationResult()

        data class Rejected(
            val httpStatus: Int,
            val message: String,
            val scheduleReason: DvrScheduleErrorReason? = null,
            val detailCode: String = RecordingDetailCodes.STREAM_ERROR,
        ) : ValidationResult()
    }

    fun parseNormalizedOrigin(rawUrl: String): NormalizedOrigin? {
        val parsed = rawUrl.trim().toParsedHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val host = StreamUrlResolver.normalizeHost(parsed.host)
        if (host.isEmpty()) return null
        return NormalizedOrigin(scheme = scheme, host = host, port = parsed.port)
    }

    fun sourceAllowsPrivateLan(source: PlaylistSourceEntity, secrets: SourceSecrets): Boolean {
        val sourceType = SourceType.fromString(source.sourceType)
        return sourceType == SourceType.HDHOMERUN ||
            StreamUrlResolver.isSourceConfiguredOnPrivateLan(sourceType, secrets)
    }

    fun allowedOriginsForSource(source: PlaylistSourceEntity, secrets: SourceSecrets): Set<NormalizedOrigin> {
        val out = LinkedHashSet<NormalizedOrigin>()
        fun addUrlOrigin(raw: String) {
            parseNormalizedOrigin(raw)?.let(out::add)
        }
        when (SourceType.fromString(source.sourceType)) {
            SourceType.XTREAM -> {
                addUrlOrigin(secrets.xtreamBaseUrl)
                addUrlOrigin(secrets.xtreamBackupBaseUrl)
                for (fb in secrets.xtreamFallbackBaseUrls) {
                    addUrlOrigin(fb)
                }
            }
            SourceType.M3U_PLAYLIST -> {
                addUrlOrigin(secrets.playlistUrl)
            }
            SourceType.STALKER -> {
                addUrlOrigin(secrets.portalUrl)
            }
            SourceType.DISPATCHARR -> {
                addUrlOrigin(secrets.dispatcharrUrl)
            }
            SourceType.JELLYFIN_LIVE -> Unit
            SourceType.HDHOMERUN -> {
                val rawHost = secrets.hdhomerunHost.trim()
                if (rawHost.isNotEmpty()) {
                    val hasScheme = rawHost.startsWith("http://", ignoreCase = true) ||
                        rawHost.startsWith("https://", ignoreCase = true)
                    val primary = parseNormalizedOrigin(if (hasScheme) rawHost else "http://$rawHost")
                    if (primary != null) {
                        out.add(primary)
                        // HDHomeRun discovery runs on port 80 while MPEG-TS tuner streams serve on port 5004.
                        if (primary.port == 80) {
                            out.add(primary.copy(port = 5004))
                        }
                    }
                }
            }
        }
        return out
    }

    fun validateFallbackUrl(
        rawUrl: String,
        source: PlaylistSourceEntity?,
        secrets: SourceSecrets,
        allowLoopback: Boolean,
    ): ValidationResult {
        val url = rawUrl.trim()
        val parsed = url.toParsedHttpUrlOrNull()
        val loopbackOk = allowLoopback && StreamUrlResolver.isLoopbackHttpUrl(url)
        if (parsed == null || (!loopbackOk && !StreamUrlResolver.isSafeHttpUrl(url))) {
            return ValidationResult.Rejected(
                httpStatus = 400,
                message = "Unsafe or invalid streamUrl",
                detailCode = RecordingDetailCodes.STREAM_ERROR,
            )
        }
        if (source == null) {
            return ValidationResult.Rejected(
                httpStatus = 400,
                message = "Unknown playlist source for streamUrl fallback",
                detailCode = RecordingDetailCodes.SOURCE_DISABLED,
            )
        }
        if (!source.enabled) {
            return ValidationResult.Rejected(
                httpStatus = 409,
                message = "Playlist source is disabled",
                scheduleReason = DvrScheduleErrorReason.SOURCE_DISABLED,
                detailCode = RecordingDetailCodes.SOURCE_DISABLED,
            )
        }
        val targetOrigin = parseNormalizedOrigin(url) ?: return ValidationResult.Rejected(
            httpStatus = 400,
            message = "Unsafe or invalid streamUrl",
            detailCode = RecordingDetailCodes.STREAM_ERROR,
        )
        val allowedOrigins = allowedOriginsForSource(source, secrets)
        if (targetOrigin !in allowedOrigins) {
            return ValidationResult.Rejected(
                httpStatus = 403,
                message = "Companion streamUrl origin does not match an enabled playlist source",
                detailCode = RecordingDetailCodes.STREAM_ERROR,
            )
        }
        val allowPrivateLan = loopbackOk || sourceAllowsPrivateLan(source, secrets)
        if (!allowPrivateLan && StreamUrlResolver.isPrivateLanHostString(parsed.host)) {
            return ValidationResult.Rejected(
                httpStatus = 403,
                message = "Private LAN companion streamUrl is not allowed for this source",
                detailCode = RecordingDetailCodes.STREAM_ERROR,
            )
        }
        return ValidationResult.Allowed(
            url = url,
            sourceId = source.id,
            allowPrivateLan = allowPrivateLan,
        )
    }
}
