package com.dialbird.app.plex

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.PlexSubtitlePolicy
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.coroutines.CancellationException
import okio.IOException

/**
 * Pure, deterministic playback planner for Plex items across all 5 branches:
 * 1. Offline completed file (`OFFLINE`, zero network)
 * 2. `FORCE_DIRECT_PLAY` (`LAN_SMB` if mapped & reachable, else raw `/library/parts/{id}/file.ext`, zero transcode)
 * 3. `FORCE_DIRECT_STREAM` (`/video/:/transcode/universal/decision` + `start.m3u8` with `subtitles=none`,
 *    strictly asserting `videoDecision == "copy"`, failing closed with [PlexForceDirectStreamRejectedException])
 * 4. `AUTO` (`LAN_SMB` -> `LAN_HTTP` Direct Play -> `TAILSCALE` Direct Play -> `WAN` Direct Play if within
 *    `remoteMaxBitrateKbps` -> `FORCE_DIRECT_STREAM` -> `CONTROLLED_TRANSCODE`). `RELAY` always plans this way
 *    and converts anything above [RELAY_MAX_KBPS]
 * 5. `CONTROLLED_TRANSCODE` (client-side subtitles unless an explicitly selected forced track
 *    is allowed by policy and the server confirms a burn decision)
 */
/**
 * P08-03: Single shared mapping from Plex subtitle streams to sidecar metadata, preserving
 * hearing-impaired flags, `languageTag` fallback, and `title` fallback across playback and downloads.
 */
internal fun PlexMediaPart.toOfflineSidecarSubtitles(
    baseUrl: String,
    token: String = "",
): List<PlexExternalSubtitle> =
    streams
        .filter { it.isSubtitle && it.key.isNotBlank() }
        .map { st ->
            PlexExternalSubtitle(
                streamId = st.id,
                language = st.language,
                languageCode = st.languageCode.ifBlank { st.languageTag },
                displayTitle = st.displayTitle.ifBlank { st.extendedDisplayTitle }.ifBlank { st.title }
                    .ifBlank { st.language.ifBlank { st.codec.uppercase() } },
                codec = st.codec,
                url = PlexClient.buildSubtitleStreamUrl(baseUrl, st.key, token, codec = st.codec),
                isDefault = st.default,
                isForced = st.forced,
                isHearingImpaired = st.hearingImpaired,
            )
        }

class PlexPlaybackPlanner(
    private val transcodeDecisionFetcher: suspend (decisionUrl: String, headers: Map<String, String>, allowPrivateLan: Boolean) -> PlexTranscodeDecision,
) {
    constructor(plexClient: PlexClient) : this(
        transcodeDecisionFetcher = { decisionUrl, headers, allowPrivateLan ->
            val origin = decisionUrl.toParsedHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid Plex decision URL")
            val response = plexClient.httpClient.executeRawAsync(
                HttpRequestSpec(
                    url = decisionUrl,
                    headers = headers,
                    zonePolicy = IptvHttpClient.OriginZonePolicy(allowPrivateLan = allowPrivateLan, rootOriginHost = origin.host),
                    registerWithSyncRequests = false,
                ),
            )
            if (response.code !in 200..299) {
                throw PlexHttpException(response.code, "Plex decision returned HTTP ${response.code}")
            }
            val reqMediaIdx = origin.queryParameter("mediaIndex")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val reqPartIdx = origin.queryParameter("partIndex")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            PlexClient.parseTranscodeDecisionResponse(
                rawJson = response.bodyText,
                requestedMediaIndex = reqMediaIdx,
                requestedPartIndex = reqPartIdx,
            )
        },
    )

    suspend fun planPlayback(
        config: PlexConfig,
        item: PlexMediaItem,
        part: PlexMediaPart? = item.primaryPart,
        route: PlexEndpointProbeResult? = null,
        modeOverride: PlexPlaybackMode? = null,
        localOfflinePath: String? = null,
        offlineExternalSubtitles: List<PlexExternalSubtitle> = emptyList(),
        selectedAudioStreamId: Long? = null,
        selectedSubtitleStreamId: Long? = null,
        canDirectPlay: Boolean = true,
        sessionIdentifier: String = PlatformCrypto.generateUuid(),
        userUuid: String? = null,
        platform: String = PlexClient.PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        playbackId: String = PlatformCrypto.generateUuid(),
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        subtitlePolicy: PlexSubtitlePolicy = PlexSubtitlePolicy.CLIENT_SIDE_NEVER_BURN,
        includeTokenInQuery: Boolean = false,
    ): PlexPlaybackPlan {
        // 1. Offline completed file -> zero network
        val offlinePath = localOfflinePath?.trim().orEmpty()
        if (offlinePath.isNotEmpty()) {
            val (offlineMediaIdx, _) = if (part != null) resolveMediaAndPartIndices(item, part) else (0 to 0)
            val offlineMedia = item.media.getOrNull(offlineMediaIdx) ?: item.primaryMedia
            return PlexPlaybackPlan(
                ratingKey = item.ratingKey,
                sessionIdentifier = sessionIdentifier,
                playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                routeTier = PlexRouteTier.OFFLINE,
                primaryUrl = offlinePath,
                isDirectPlay = true,
                isOffline = true,
                externalSubtitles = applySubtitleSelection(offlineExternalSubtitles, selectedSubtitleStreamId),
                explicitSubtitleSelection = selectedSubtitleStreamId != null,
                explicitAudioSelection = selectedAudioStreamId != null,
                selectedAudioStreamId = selectedAudioStreamId,
                selectedSubtitleStreamId = selectedSubtitleStreamId,
                bitrateKbps = offlineMedia?.bitrateKbps ?: 0,
                container = part?.container.orEmpty().ifBlank { offlineMedia?.container.orEmpty() },
                playbackId = playbackId,
            )
        }

        val activeRoute = route ?: throw IllegalStateException("No reachable Plex server endpoint")
        val mediaPart = part ?: throw IllegalStateException("Plex item ${item.ratingKey} has no playable media part")
        val (mediaIndex, partIndex) = resolveMediaAndPartIndices(item, mediaPart)
        val chosenMedia = item.media.getOrNull(mediaIndex) ?: item.primaryMedia
        check(!config.hasTrackedHomeUsers || !userUuid.isNullOrBlank()) { "Plex Home identity required" }
        val token = config.effectiveTokenForUser(userUuid, strict = config.hasTrackedHomeUsers || !userUuid.isNullOrBlank())
        check(token.isNotBlank()) { "Plex playback credential unavailable" }
        val clientId = config.clientIdentifier.ifBlank { "dialbird" }
        val baseUrl = activeRoute.baseUrl.trimEnd('/')
        val allowPrivateLan = !activeRoute.tier.isRemote ||
            (baseUrl.toParsedHttpUrlOrNull()?.host?.let {
                StreamUrlResolver.isPrivateLanHostString(it) || LanHostAddressPolicy.isTailscaleMagicDnsHost(it)
            } == true)
        val headers = PlexClient.buildPlexHeaders(
            token = token,
            clientIdentifier = clientId,
            platform = platform,
            extraHeaders = mapOf("X-Plex-Session-Identifier" to sessionIdentifier),
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
        )
        val queryToken = if (includeTokenInQuery) token else ""
        val chosenAudioStreamId = selectedAudioStreamId
            ?: mediaPart.streams.firstOrNull { it.isAudio && it.selected }?.id
        val chosenSubtitleStreamId = selectedSubtitleStreamId
            ?: mediaPart.streams.firstOrNull { it.isSubtitle && it.selected && it.id > 0L }?.id
        val requestedMode = modeOverride ?: config.preferredPlaybackMode
        val ctx = PlanContext(
            // The HTTP direct play plan; each branch copies it and changes only what differs.
            plan = PlexPlaybackPlan(
                ratingKey = item.ratingKey,
                sessionIdentifier = sessionIdentifier,
                // Relay cannot carry an original file, so a forced direct mode would only stall there.
                playbackMode = if (activeRoute.tier == PlexRouteTier.RELAY && requestedMode != PlexPlaybackMode.CONTROLLED_TRANSCODE) {
                    PlexPlaybackMode.AUTO
                } else {
                    requestedMode
                },
                routeTier = if (activeRoute.tier == PlexRouteTier.LAN_SMB) PlexRouteTier.LAN_HTTP else activeRoute.tier,
                primaryUrl = PlexClient.buildDirectFileUrl(baseUrl, mediaPart.key, queryToken),
                apiBaseUrl = baseUrl,
                token = token,
                externalSubtitles = if (chosenSubtitleStreamId == 0L) emptyList() else {
                    applySubtitleSelection(buildClientSideSubtitles(baseUrl, mediaPart, queryToken), chosenSubtitleStreamId)
                },
                selectedAudioStreamId = chosenAudioStreamId,
                selectedSubtitleStreamId = chosenSubtitleStreamId,
                bitrateKbps = chosenMedia?.bitrateKbps ?: 0,
                container = mediaPart.container.ifBlank { chosenMedia?.container.orEmpty() },
                allowPrivateLan = allowPrivateLan,
                headers = headers,
                playbackId = playbackId,
                explicitSubtitleSelection = selectedSubtitleStreamId != null,
                explicitAudioSelection = selectedAudioStreamId != null,
            ),
            request = PlexTranscodeRequest(
                baseUrl = baseUrl,
                clientIdentifier = clientId,
                sessionIdentifier = sessionIdentifier,
                ratingKey = item.ratingKey,
                audioStreamId = chosenAudioStreamId,
                mediaIndex = mediaIndex,
                partIndex = partIndex,
                location = PlexClient.transcodeLocationForTier(activeRoute.tier),
                platform = platform,
                platformVersion = platformVersion,
                device = device,
                deviceName = deviceName,
                playbackId = playbackId,
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
            ),
            queryToken = queryToken,
            smbUri = if (activeRoute.tier == PlexRouteTier.LAN_SMB) {
                PlexEndpointRacer.resolveSmbTarget(config, baseUrl, mediaPart.file)?.plexSmbUri
            } else {
                null
            },
            // A server default or a forced flag alone must never change the video stream.
            forcedBurnStreamId = selectedSubtitleStreamId?.takeIf { id ->
                id > 0L && subtitlePolicy == PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED &&
                    mediaPart.streams.any { it.id == id && it.isSubtitle && it.forced }
            },
        )

        return when (ctx.plan.playbackMode) {
            PlexPlaybackMode.FORCE_DIRECT_PLAY -> directPlayPlan(ctx)
            PlexPlaybackMode.FORCE_DIRECT_STREAM -> directStreamPlan(ctx)
            PlexPlaybackMode.CONTROLLED_TRANSCODE -> controlledTranscodePlan(ctx, config)
            PlexPlaybackMode.AUTO -> planAuto(ctx, config, canDirectPlay)
        }
    }

    private class PlanContext(
        val plan: PlexPlaybackPlan,
        val request: PlexTranscodeRequest,
        val queryToken: String,
        val smbUri: String?,
        val forcedBurnStreamId: Long?,
    )

    private suspend fun planAuto(ctx: PlanContext, config: PlexConfig, canDirectPlay: Boolean): PlexPlaybackPlan {
        val capKbps = remoteCapKbps(ctx.plan.routeTier, config)
        // An unknown bitrate is too much for relay.
        val withinCap = capKbps == 0 || ctx.plan.bitrateKbps <= capKbps &&
            (ctx.plan.bitrateKbps > 0 || ctx.plan.routeTier != PlexRouteTier.RELAY)

        if (canDirectPlay && withinCap) {
            val decision = if (ctx.smbUri != null) null else try {
                fetchDecision(ctx, ctx.request.copy(directPlay = true, directStream = false))
            } catch (err: Throwable) {
                if (err is CancellationException || isAuthError(err)) throw err
                null
            }
            if (!shouldFallbackFromDirectPlay(decision)) {
                val direct = directPlayPlan(ctx, decision)
                if (capKbps == 0 || direct.bitrateKbps in 1..capKbps) return direct
            }
        }

        if (withinCap) {
            runSuspendCatching { directStreamPlan(ctx) }
                .onSuccess { if (capKbps == 0 || it.bitrateKbps in 1..capKbps) return it }
                .onFailure { if (isAuthError(it)) throw it }
        }
        return controlledTranscodePlan(ctx, config)
    }

    /** The most a remote route may carry, or 0 for no limit. */
    private fun remoteCapKbps(tier: PlexRouteTier, config: PlexConfig): Int {
        val userCap = config.remoteMaxBitrateKbps.coerceAtLeast(0)
        return when (tier) {
            PlexRouteTier.WAN -> userCap
            PlexRouteTier.RELAY -> if (userCap > 0) minOf(userCap, RELAY_MAX_KBPS) else RELAY_MAX_KBPS
            else -> 0
        }
    }

    private fun directPlayPlan(ctx: PlanContext, decision: PlexTranscodeDecision? = null): PlexPlaybackPlan {
        val plan = ctx.plan.copy(
            isDirectPlay = true,
            bitrateKbps = decision?.bitrateKbps?.takeIf { it > 0 } ?: ctx.plan.bitrateKbps,
            container = decision?.container.orEmpty().ifBlank { ctx.plan.container },
        )
        val smbUri = ctx.smbUri ?: return plan
        return plan.copy(
            routeTier = PlexRouteTier.LAN_SMB,
            primaryUrl = smbUri,
            fallbackUrl = plan.primaryUrl,
            smbPath = smbUri,
        )
    }

    private suspend fun directStreamPlan(ctx: PlanContext): PlexPlaybackPlan {
        val decision = fetchDecision(ctx, ctx.request)
        if (!decision.videoDecision.equals("copy", ignoreCase = true)) {
            throw PlexForceDirectStreamRejectedException(
                videoDecision = decision.videoDecision.ifBlank { "unknown" },
                reason = decision.generalDecisionText
                    .ifBlank { decision.mdeDecisionText }
                    .ifBlank { decision.transcodeDecisionText },
            )
        }
        if (decision.generalDecisionCode >= 2000) throw IOException("Plex declined this playback request")
        val mismatch = when {
            !MediaCodecProfilePolicy.plexCodecAllowed(
                decision.videoCodec,
                MediaCodecProfilePolicy.plexDirectStreamVideoCodecs(ctx.request.deviceCapabilities),
            ) -> "video codec ${decision.videoCodec}"
            !MediaCodecProfilePolicy.plexCodecAllowed(
                decision.audioCodec,
                MediaCodecProfilePolicy.plexDirectStreamAudioCodecs(ctx.request.deviceCapabilities, ctx.request.ffmpegAudioAvailable),
            ) -> "audio codec ${decision.audioCodec}"
            ctx.request.audioStreamId != null && decision.audioStreamId != null &&
                decision.audioStreamId != ctx.request.audioStreamId -> "another audio track"
            else -> null
        }
        if (mismatch != null) throw PlexForceDirectStreamRejectedException(decision.videoDecision, mismatch)
        return ctx.plan.copy(
            primaryUrl = PlexClient.buildTranscodeStartUrl(ctx.request, ctx.queryToken),
            isDirectStream = true,
            bitrateKbps = decision.bitrateKbps.takeIf { it > 0 } ?: ctx.plan.bitrateKbps,
            container = decision.container.ifBlank { ctx.plan.container },
        )
    }

    private suspend fun controlledTranscodePlan(ctx: PlanContext, config: PlexConfig): PlexPlaybackPlan {
        val targetBitrateKbps = listOf(
            remoteCapKbps(ctx.plan.routeTier, config),
            config.transcodeMaxBitrateKbps,
        ).filter { it > 0 }.minOrNull()?.coerceAtLeast(MIN_TRANSCODE_BITRATE_KBPS) ?: DEFAULT_TRANSCODE_BITRATE_KBPS

        var request = ctx.request.copy(
            maxVideoBitrateKbps = targetBitrateKbps,
            videoResolution = if (ctx.plan.routeTier == PlexRouteTier.RELAY) RELAY_RESOLUTION else "",
            controlledTranscode = true,
            forcedBurnStreamId = ctx.forcedBurnStreamId,
        )
        var headers = ctx.plan.headers
        // Fail closed when /decision fails so we never emit an unregistered start.m3u8 session.
        var decision = fetchDecision(ctx, request)
        // Keep rendering locally if the server declines forced burn-in.
        if (ctx.forcedBurnStreamId != null &&
            (decision.generalDecisionCode >= 2000 || !decision.subtitleDecision.equals("burn", ignoreCase = true))
        ) {
            // Subtitle parameters changed from burn -> none: rotate session ID and re-register /decision
            // so start.m3u8 matches the server's registered transcode session.
            request = request.copy(sessionIdentifier = PlatformCrypto.generateUuid(), forcedBurnStreamId = null)
            headers = headers + ("X-Plex-Session-Identifier" to request.sessionIdentifier)
            decision = fetchDecision(ctx, request, headers)
        }
        if (decision.generalDecisionCode >= 2000) throw IOException("Plex declined this playback request")
        val burned = request.forcedBurnStreamId != null
        return ctx.plan.copy(
            sessionIdentifier = request.sessionIdentifier,
            primaryUrl = PlexClient.buildTranscodeStartUrl(request, ctx.queryToken),
            isTranscode = true,
            subtitlesBurnedIn = burned,
            externalSubtitles = if (burned) emptyList() else ctx.plan.externalSubtitles,
            grantedAudioStreamId = decision.audioStreamId,
            requestedBitrateKbps = targetBitrateKbps,
            bitrateKbps = decision.bitrateKbps.takeIf { it > 0 } ?: targetBitrateKbps,
            container = decision.container.ifBlank { "mpegts" },
            headers = headers,
        )
    }

    private suspend fun fetchDecision(
        ctx: PlanContext,
        request: PlexTranscodeRequest,
        headers: Map<String, String> = ctx.plan.headers,
    ): PlexTranscodeDecision = transcodeDecisionFetcher(
        PlexClient.buildTranscodeDecisionUrl(request, ctx.queryToken),
        headers,
        ctx.plan.allowPrivateLan,
    )

    private fun isAuthError(err: Throwable): Boolean {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is PlexHttpException && (cur.statusCode == 401 || cur.statusCode == 403)) {
                return true
            }
            val msg = cur.message.orEmpty()
            if ("HTTP 401" in msg || "HTTP 403" in msg || "(401)" in msg || "(403)" in msg) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun shouldFallbackFromDirectPlay(decision: PlexTranscodeDecision?): Boolean {
        if (decision == null) return false
        if (decision.generalDecisionCode >= 2000) return true
        if (decision.videoDecision.equals("transcode", ignoreCase = true)) return true
        if (decision.audioDecision.equals("transcode", ignoreCase = true)) return true
        if (decision.generalDecisionCode == 1001) return true
        return false
    }

    private fun resolveMediaAndPartIndices(
        item: PlexMediaItem,
        mediaPart: PlexMediaPart,
    ): Pair<Int, Int> {
        if (mediaPart.id > 0L) {
            item.media.forEachIndexed { mIdx, version ->
                val pIdx = version.parts.indexOfFirst { it.id == mediaPart.id }
                if (pIdx >= 0) return mIdx to pIdx
            }
        }
        if (mediaPart.key.isNotBlank()) {
            item.media.forEachIndexed { mIdx, version ->
                val pIdx = version.parts.indexOfFirst { it.key == mediaPart.key }
                if (pIdx >= 0) return mIdx to pIdx
            }
        }
        return 0 to 0
    }

    private fun applySubtitleSelection(
        subtitles: List<PlexExternalSubtitle>,
        streamId: Long?,
    ): List<PlexExternalSubtitle> = when (streamId) {
        null -> subtitles
        0L -> emptyList()
        else -> subtitles.map { it.copy(isDefault = it.streamId == streamId) }
    }

    private fun buildClientSideSubtitles(
        baseUrl: String,
        part: PlexMediaPart,
        token: String,
    ): List<PlexExternalSubtitle> = part.toOfflineSidecarSubtitles(baseUrl = baseUrl, token = token)

    companion object {
        const val DEFAULT_TRANSCODE_BITRATE_KBPS = 12_000
        const val MIN_TRANSCODE_BITRATE_KBPS = 500

        /** Plex limits a relay stream to 2 Mbps. This is video only and leaves room for a copied audio track. */
        const val RELAY_MAX_KBPS = 1_200
        const val RELAY_RESOLUTION = "1280x720"
    }
}
