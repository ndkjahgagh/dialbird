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
 *    `remoteMaxBitrateKbps` -> `FORCE_DIRECT_STREAM` -> `CONTROLLED_TRANSCODE`)
 * 5. `CONTROLLED_TRANSCODE` (client-side subtitles unless an explicitly selected forced track
 *    is allowed by policy and the server confirms a burn decision)
 */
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
            PlexClient.parseTranscodeDecisionResponse(response.bodyText)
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
        val allowPrivateLan = activeRoute.tier != PlexRouteTier.WAN ||
            (baseUrl.toParsedHttpUrlOrNull()?.host?.let(StreamUrlResolver::isPrivateLanHostString) == true)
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
        val directHttpUrl = PlexClient.buildDirectFileUrl(baseUrl, mediaPart.key, queryToken)
        val smbTarget = if (activeRoute.tier == PlexRouteTier.LAN_SMB) {
            PlexEndpointRacer.resolveSmbTarget(config, baseUrl, mediaPart.file)
        } else {
            null
        }

        val requestedMode = modeOverride ?: config.preferredPlaybackMode
        val mediaBitrateKbps = chosenMedia?.bitrateKbps ?: 0
        val container = mediaPart.container.ifBlank { chosenMedia?.container.orEmpty() }
        val location = PlexClient.transcodeLocationForTier(activeRoute.tier)
        val effectiveAudioStreamId = selectedAudioStreamId
            ?: mediaPart.streams.firstOrNull { it.isAudio && it.selected }?.id
        val effectiveSubtitleStreamId = selectedSubtitleStreamId
            ?: mediaPart.streams.firstOrNull { it.isSubtitle && it.selected && it.id > 0L }?.id
        val clientSubtitles = if (effectiveSubtitleStreamId == 0L) emptyList() else {
            applySubtitleSelection(buildClientSideSubtitles(baseUrl, mediaPart, queryToken), effectiveSubtitleStreamId)
        }
        // A server default or a forced flag alone must never change the video stream.
        val forcedBurnStreamId = selectedSubtitleStreamId?.takeIf { id ->
            id > 0L && subtitlePolicy == PlexSubtitlePolicy.ALLOW_BURN_IF_FORCED &&
                mediaPart.streams.any { it.id == id && it.isSubtitle && it.forced }
        }

        val plan = when (requestedMode) {
            PlexPlaybackMode.FORCE_DIRECT_PLAY -> buildDirectPlayPlan(
                item = item,
                route = activeRoute,
                baseUrl = baseUrl,
                token = token,
                directHttpUrl = directHttpUrl,
                smbTarget = smbTarget,
                clientSubtitles = clientSubtitles,
                selectedAudioStreamId = effectiveAudioStreamId,
                selectedSubtitleStreamId = effectiveSubtitleStreamId,
                bitrateKbps = mediaBitrateKbps,
                container = container,
                allowPrivateLan = allowPrivateLan,
                headers = headers,
                sessionIdentifier = sessionIdentifier,
                playbackMode = PlexPlaybackMode.FORCE_DIRECT_PLAY,
                playbackId = playbackId,
            )

            PlexPlaybackMode.FORCE_DIRECT_STREAM -> buildForceDirectStreamPlan(
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                item = item,
                route = activeRoute,
                baseUrl = baseUrl,
                token = token,
                clientId = clientId,
                sessionIdentifier = sessionIdentifier,
                clientSubtitles = clientSubtitles,
                selectedAudioStreamId = effectiveAudioStreamId,
                selectedSubtitleStreamId = effectiveSubtitleStreamId,
                bitrateKbps = mediaBitrateKbps,
                container = container,
                allowPrivateLan = allowPrivateLan,
                headers = headers,
                mediaIndex = mediaIndex,
                partIndex = partIndex,
                location = location,
                platform = platform,
                platformVersion = platformVersion,
                device = device,
                deviceName = deviceName,
                playbackId = playbackId,
                includeTokenInQuery = includeTokenInQuery,
            )

            PlexPlaybackMode.CONTROLLED_TRANSCODE -> buildControlledTranscodePlan(
                forcedBurnStreamId = forcedBurnStreamId,
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                config = config,
                item = item,
                route = activeRoute,
                baseUrl = baseUrl,
                token = token,
                clientId = clientId,
                sessionIdentifier = sessionIdentifier,
                clientSubtitles = clientSubtitles,
                selectedAudioStreamId = effectiveAudioStreamId,
                selectedSubtitleStreamId = effectiveSubtitleStreamId,
                container = container,
                allowPrivateLan = allowPrivateLan,
                headers = headers,
                mediaIndex = mediaIndex,
                partIndex = partIndex,
                location = location,
                platform = platform,
                platformVersion = platformVersion,
                device = device,
                deviceName = deviceName,
                playbackId = playbackId,
                includeTokenInQuery = includeTokenInQuery,
            )

            PlexPlaybackMode.AUTO -> planAuto(
                forcedBurnStreamId = forcedBurnStreamId,
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                config = config,
                item = item,
                route = activeRoute,
                baseUrl = baseUrl,
                token = token,
                clientId = clientId,
                sessionIdentifier = sessionIdentifier,
                directHttpUrl = directHttpUrl,
                smbTarget = smbTarget,
                clientSubtitles = clientSubtitles,
                selectedAudioStreamId = effectiveAudioStreamId,
                selectedSubtitleStreamId = effectiveSubtitleStreamId,
                canDirectPlay = canDirectPlay,
                mediaBitrateKbps = mediaBitrateKbps,
                container = container,
                allowPrivateLan = allowPrivateLan,
                headers = headers,
                mediaIndex = mediaIndex,
                partIndex = partIndex,
                location = location,
                platform = platform,
                platformVersion = platformVersion,
                device = device,
                deviceName = deviceName,
                playbackId = playbackId,
                includeTokenInQuery = includeTokenInQuery,
            )
        }
        return plan.copy(
            explicitSubtitleSelection = selectedSubtitleStreamId != null,
            explicitAudioSelection = selectedAudioStreamId != null,
        )
    }

    private suspend fun planAuto(
        forcedBurnStreamId: Long?,
        config: PlexConfig,
        item: PlexMediaItem,
        route: PlexEndpointProbeResult,
        baseUrl: String,
        token: String,
        clientId: String,
        sessionIdentifier: String,
        directHttpUrl: String,
        smbTarget: ResolvedPlexSmbTarget?,
        clientSubtitles: List<PlexExternalSubtitle>,
        selectedAudioStreamId: Long?,
        selectedSubtitleStreamId: Long?,
        canDirectPlay: Boolean,
        mediaBitrateKbps: Int,
        container: String,
        allowPrivateLan: Boolean,
        headers: Map<String, String>,
        mediaIndex: Int,
        partIndex: Int,
        location: String,
        platform: String,
        platformVersion: String,
        device: String,
        deviceName: String,
        playbackId: String,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        includeTokenInQuery: Boolean = false,
    ): PlexPlaybackPlan {
        val withinWanCap = route.tier != PlexRouteTier.WAN ||
            config.remoteMaxBitrateKbps <= 0 ||
            mediaBitrateKbps <= 0 ||
            mediaBitrateKbps <= config.remoteMaxBitrateKbps

        if (canDirectPlay && withinWanCap) {
            val useSmb = route.tier == PlexRouteTier.LAN_SMB && smbTarget != null
            val directPlayDecision = if (!useSmb) {
                evaluateDecision(
                    deviceCapabilities = deviceCapabilities,
                    ffmpegAudioAvailable = ffmpegAudioAvailable,
                    baseUrl = baseUrl,
                    token = token,
                    clientId = clientId,
                    sessionIdentifier = sessionIdentifier,
                    ratingKey = item.ratingKey,
                    directPlay = true,
                    directStream = false,
                    controlledTranscode = false,
                    audioStreamId = selectedAudioStreamId,
                    mediaIndex = mediaIndex,
                    partIndex = partIndex,
                    location = location,
                    platform = platform,
                    platformVersion = platformVersion,
                    device = device,
                    deviceName = deviceName,
                    playbackId = playbackId,
                    headers = headers,
                    allowPrivateLan = allowPrivateLan,
                    failOpen = true,
                    includeTokenInQuery = includeTokenInQuery,
                )
            } else {
                null
            }
            if (!shouldFallbackFromDirectPlay(directPlayDecision)) {
                return buildDirectPlayPlan(
                    item = item,
                    route = route,
                    baseUrl = baseUrl,
                    token = token,
                    directHttpUrl = directHttpUrl,
                    smbTarget = smbTarget,
                    clientSubtitles = clientSubtitles,
                    selectedAudioStreamId = selectedAudioStreamId,
                    selectedSubtitleStreamId = selectedSubtitleStreamId,
                    bitrateKbps = directPlayDecision?.bitrateKbps?.takeIf { it > 0 } ?: mediaBitrateKbps,
                    container = directPlayDecision?.container?.ifBlank { container } ?: container,
                    allowPrivateLan = allowPrivateLan,
                    headers = headers,
                    sessionIdentifier = sessionIdentifier,
                    playbackMode = PlexPlaybackMode.AUTO,
                    playbackId = playbackId,
                )
            }
        }

        if (withinWanCap) {
            val directStreamAttempt = runSuspendCatching {
                buildForceDirectStreamPlan(
                    deviceCapabilities = deviceCapabilities,
                    ffmpegAudioAvailable = ffmpegAudioAvailable,
                    item = item,
                    route = route,
                    baseUrl = baseUrl,
                    token = token,
                    clientId = clientId,
                    sessionIdentifier = sessionIdentifier,
                    clientSubtitles = clientSubtitles,
                    selectedAudioStreamId = selectedAudioStreamId,
                    selectedSubtitleStreamId = selectedSubtitleStreamId,
                    bitrateKbps = mediaBitrateKbps,
                    container = container,
                    allowPrivateLan = allowPrivateLan,
                    headers = headers,
                    mediaIndex = mediaIndex,
                    partIndex = partIndex,
                    location = location,
                    platform = platform,
                    platformVersion = platformVersion,
                    device = device,
                    deviceName = deviceName,
                    playbackId = playbackId,
                    playbackMode = PlexPlaybackMode.AUTO,
                    includeTokenInQuery = includeTokenInQuery,
                )
            }
            if (directStreamAttempt.isSuccess) {
                return directStreamAttempt.getOrThrow()
            }
            directStreamAttempt.exceptionOrNull()?.let { err ->
                if (isAuthError(err)) throw err
            }
        }

        return buildControlledTranscodePlan(
            forcedBurnStreamId = forcedBurnStreamId,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
            config = config,
            item = item,
            route = route,
            baseUrl = baseUrl,
            token = token,
            clientId = clientId,
            sessionIdentifier = sessionIdentifier,
            clientSubtitles = clientSubtitles,
            selectedAudioStreamId = selectedAudioStreamId,
            selectedSubtitleStreamId = selectedSubtitleStreamId,
            container = container,
            allowPrivateLan = allowPrivateLan,
            headers = headers,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
            playbackMode = PlexPlaybackMode.AUTO,
            includeTokenInQuery = includeTokenInQuery,
        )
    }

    private fun buildDirectPlayPlan(
        item: PlexMediaItem,
        route: PlexEndpointProbeResult,
        baseUrl: String,
        token: String,
        directHttpUrl: String,
        smbTarget: ResolvedPlexSmbTarget?,
        clientSubtitles: List<PlexExternalSubtitle>,
        selectedAudioStreamId: Long?,
        selectedSubtitleStreamId: Long?,
        bitrateKbps: Int,
        container: String,
        allowPrivateLan: Boolean,
        headers: Map<String, String>,
        sessionIdentifier: String,
        playbackMode: PlexPlaybackMode,
        playbackId: String,
    ): PlexPlaybackPlan {
        val useSmb = route.tier == PlexRouteTier.LAN_SMB && smbTarget != null
        val effectiveTier = if (useSmb) PlexRouteTier.LAN_SMB else if (route.tier == PlexRouteTier.LAN_SMB) PlexRouteTier.LAN_HTTP else route.tier
        return PlexPlaybackPlan(
            ratingKey = item.ratingKey,
            sessionIdentifier = sessionIdentifier,
            playbackMode = playbackMode,
            routeTier = effectiveTier,
            primaryUrl = if (useSmb) smbTarget!!.plexSmbUri else directHttpUrl,
            fallbackUrl = if (useSmb) directHttpUrl else null,
            apiBaseUrl = baseUrl,
            token = token,
            isDirectPlay = true,
            smbPath = if (useSmb) smbTarget!!.plexSmbUri else null,
            externalSubtitles = clientSubtitles,
            selectedAudioStreamId = selectedAudioStreamId,
            selectedSubtitleStreamId = selectedSubtitleStreamId,
            bitrateKbps = bitrateKbps,
            container = container,
            allowPrivateLan = allowPrivateLan,
            headers = headers,
            playbackId = playbackId,
        )
    }

    private suspend fun buildForceDirectStreamPlan(
        item: PlexMediaItem,
        route: PlexEndpointProbeResult,
        baseUrl: String,
        token: String,
        clientId: String,
        sessionIdentifier: String,
        clientSubtitles: List<PlexExternalSubtitle>,
        selectedAudioStreamId: Long?,
        selectedSubtitleStreamId: Long?,
        bitrateKbps: Int,
        container: String,
        allowPrivateLan: Boolean,
        headers: Map<String, String>,
        mediaIndex: Int,
        partIndex: Int,
        location: String,
        platform: String,
        platformVersion: String,
        device: String,
        deviceName: String,
        playbackId: String,
        playbackMode: PlexPlaybackMode = PlexPlaybackMode.FORCE_DIRECT_STREAM,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        includeTokenInQuery: Boolean = false,
    ): PlexPlaybackPlan {
        val decision = evaluateDecision(
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
            baseUrl = baseUrl,
            token = token,
            clientId = clientId,
            sessionIdentifier = sessionIdentifier,
            ratingKey = item.ratingKey,
            directPlay = false,
            directStream = true,
            controlledTranscode = false,
            audioStreamId = selectedAudioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
            failOpen = false,
            includeTokenInQuery = includeTokenInQuery,
        ) ?: PlexTranscodeDecision()
        if (!decision.videoDecision.equals("copy", ignoreCase = true)) {
            throw PlexForceDirectStreamRejectedException(
                videoDecision = decision.videoDecision.ifBlank { "unknown" },
                reason = decision.generalDecisionText
                    .ifBlank { decision.mdeDecisionText }
                    .ifBlank { decision.transcodeDecisionText },
            )
        }
        if (decision.generalDecisionCode >= 2000) throw IOException("Plex declined this playback request")
        val queryToken = if (includeTokenInQuery) token else ""
        val startUrl = PlexClient.buildTranscodeStartUrl(
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
            baseUrl = baseUrl,
            token = queryToken,
            clientIdentifier = clientId,
            sessionIdentifier = sessionIdentifier,
            ratingKey = item.ratingKey,
            directPlay = false,
            directStream = true,
            controlledTranscode = false,
            audioStreamId = selectedAudioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
        )
        val effectiveTier = if (route.tier == PlexRouteTier.LAN_SMB) PlexRouteTier.LAN_HTTP else route.tier
        return PlexPlaybackPlan(
            ratingKey = item.ratingKey,
            sessionIdentifier = sessionIdentifier,
            playbackMode = playbackMode,
            routeTier = effectiveTier,
            primaryUrl = startUrl,
            apiBaseUrl = baseUrl,
            token = token,
            isDirectStream = true,
            externalSubtitles = clientSubtitles,
            selectedAudioStreamId = selectedAudioStreamId,
            selectedSubtitleStreamId = selectedSubtitleStreamId,
            bitrateKbps = decision.bitrateKbps.takeIf { it > 0 } ?: bitrateKbps,
            container = decision.container.ifBlank { container },
            allowPrivateLan = allowPrivateLan,
            headers = headers,
            playbackId = playbackId,
        )
    }

    private suspend fun buildControlledTranscodePlan(
        forcedBurnStreamId: Long?,
        config: PlexConfig,
        item: PlexMediaItem,
        route: PlexEndpointProbeResult,
        baseUrl: String,
        token: String,
        clientId: String,
        sessionIdentifier: String,
        clientSubtitles: List<PlexExternalSubtitle>,
        selectedAudioStreamId: Long?,
        selectedSubtitleStreamId: Long?,
        container: String,
        allowPrivateLan: Boolean,
        headers: Map<String, String>,
        mediaIndex: Int,
        partIndex: Int,
        location: String,
        platform: String,
        platformVersion: String,
        device: String,
        deviceName: String,
        playbackId: String,
        playbackMode: PlexPlaybackMode = PlexPlaybackMode.CONTROLLED_TRANSCODE,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        includeTokenInQuery: Boolean = false,
    ): PlexPlaybackPlan {
        val targetBitrateKbps = when {
            route.tier == PlexRouteTier.WAN && config.remoteMaxBitrateKbps > 0 && config.transcodeMaxBitrateKbps > 0 ->
                minOf(config.remoteMaxBitrateKbps, config.transcodeMaxBitrateKbps)
            route.tier == PlexRouteTier.WAN && config.remoteMaxBitrateKbps > 0 ->
                config.remoteMaxBitrateKbps
            config.transcodeMaxBitrateKbps > 0 ->
                config.transcodeMaxBitrateKbps
            else -> DEFAULT_TRANSCODE_BITRATE_KBPS
        }.coerceAtLeast(MIN_TRANSCODE_BITRATE_KBPS)

        // Fail closed when /decision fails so we never emit an unregistered start.m3u8 session.
        var decision = evaluateDecision(
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
            baseUrl = baseUrl,
            token = token,
            clientId = clientId,
            sessionIdentifier = sessionIdentifier,
            ratingKey = item.ratingKey,
            directPlay = false,
            directStream = true,
            maxVideoBitrateKbps = targetBitrateKbps,
            controlledTranscode = true,
            forcedBurnStreamId = forcedBurnStreamId,
            audioStreamId = selectedAudioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
            headers = headers,
            allowPrivateLan = allowPrivateLan,
            failOpen = false,
            includeTokenInQuery = includeTokenInQuery,
        ) ?: throw IOException("Plex transcode /decision returned no response")

        // Keep rendering locally if the server declines forced burn-in.
        val confirmedBurn = forcedBurnStreamId?.takeIf {
            decision.generalDecisionCode < 2000 &&
                decision.subtitleDecision.equals("burn", ignoreCase = true)
        }
        var effectiveSessionId = sessionIdentifier
        var effectiveHeaders = headers
        if (forcedBurnStreamId != null && confirmedBurn == null) {
            // Subtitle parameters changed from burn -> none: rotate session ID and re-register /decision
            // so start.m3u8 matches the server's registered transcode session.
            effectiveSessionId = PlatformCrypto.generateUuid()
            effectiveHeaders = headers + ("X-Plex-Session-Identifier" to effectiveSessionId)
            decision = evaluateDecision(
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                baseUrl = baseUrl,
                token = token,
                clientId = clientId,
                sessionIdentifier = effectiveSessionId,
                ratingKey = item.ratingKey,
                directPlay = false,
                directStream = true,
                maxVideoBitrateKbps = targetBitrateKbps,
                controlledTranscode = true,
                forcedBurnStreamId = null,
                audioStreamId = selectedAudioStreamId,
                mediaIndex = mediaIndex,
                partIndex = partIndex,
                location = location,
                platform = platform,
                platformVersion = platformVersion,
                device = device,
                deviceName = deviceName,
                playbackId = playbackId,
                headers = effectiveHeaders,
                allowPrivateLan = allowPrivateLan,
                failOpen = false,
                includeTokenInQuery = includeTokenInQuery,
            ) ?: throw IOException("Plex transcode /decision returned no response after subtitle fallback")
        }
        if (decision.generalDecisionCode >= 2000) throw IOException("Plex declined this playback request")
        val queryToken = if (includeTokenInQuery) token else ""
        val startUrl = PlexClient.buildTranscodeStartUrl(
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
            baseUrl = baseUrl,
            token = queryToken,
            clientIdentifier = clientId,
            sessionIdentifier = effectiveSessionId,
            ratingKey = item.ratingKey,
            directPlay = false,
            directStream = true,
            maxVideoBitrateKbps = targetBitrateKbps,
            controlledTranscode = true,
            forcedBurnStreamId = confirmedBurn,
            audioStreamId = selectedAudioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
        )
        val effectiveTier = if (route.tier == PlexRouteTier.LAN_SMB) PlexRouteTier.LAN_HTTP else route.tier
        return PlexPlaybackPlan(
            ratingKey = item.ratingKey,
            sessionIdentifier = effectiveSessionId,
            playbackMode = playbackMode,
            routeTier = effectiveTier,
            primaryUrl = startUrl,
            apiBaseUrl = baseUrl,
            token = token,
            isTranscode = true,
            subtitlesBurnedIn = confirmedBurn != null,
            externalSubtitles = if (confirmedBurn == null) clientSubtitles else emptyList(),
            selectedAudioStreamId = selectedAudioStreamId,
            selectedSubtitleStreamId = selectedSubtitleStreamId,
            bitrateKbps = decision.bitrateKbps.takeIf { it in 1..targetBitrateKbps } ?: targetBitrateKbps,
            container = decision.container.ifBlank { "mpegts" },
            allowPrivateLan = allowPrivateLan,
            headers = effectiveHeaders,
            playbackId = playbackId,
        )
    }

    suspend fun evaluateDecision(
        baseUrl: String,
        token: String,
        clientId: String,
        sessionIdentifier: String,
        ratingKey: String,
        directPlay: Boolean,
        directStream: Boolean,
        maxVideoBitrateKbps: Int = 0,
        videoResolution: String = "",
        controlledTranscode: Boolean = false,
        audioStreamId: Long? = null,
        mediaIndex: Int = 0,
        partIndex: Int = 0,
        location: String = "wan",
        platform: String = PlexClient.PLEX_PLATFORM,
        platformVersion: String = "",
        device: String = "",
        deviceName: String = "",
        playbackId: String? = null,
        headers: Map<String, String> = emptyMap(),
        allowPrivateLan: Boolean = false,
        failOpen: Boolean = true,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        forcedBurnStreamId: Long? = null,
        includeTokenInQuery: Boolean = headers.keys.none { it.equals("X-Plex-Token", ignoreCase = true) },
    ): PlexTranscodeDecision? {
        val queryToken = if (includeTokenInQuery) token else ""
        val decisionUrl = PlexClient.buildTranscodeDecisionUrl(
            forcedBurnStreamId = forcedBurnStreamId,
            deviceCapabilities = deviceCapabilities,
            ffmpegAudioAvailable = ffmpegAudioAvailable,
            baseUrl = baseUrl,
            token = queryToken,
            clientIdentifier = clientId,
            sessionIdentifier = sessionIdentifier,
            ratingKey = ratingKey,
            directPlay = directPlay,
            directStream = directStream,
            maxVideoBitrateKbps = maxVideoBitrateKbps,
            videoResolution = videoResolution,
            controlledTranscode = controlledTranscode,
            audioStreamId = audioStreamId,
            mediaIndex = mediaIndex,
            partIndex = partIndex,
            location = location,
            platform = platform,
            platformVersion = platformVersion,
            device = device,
            deviceName = deviceName,
            playbackId = playbackId,
        )
        return try {
            transcodeDecisionFetcher(decisionUrl, headers, allowPrivateLan)
        } catch (err: Throwable) {
            if (err is CancellationException || !failOpen || isAuthError(err)) throw err
            null
        }
    }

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
    ): List<PlexExternalSubtitle> =
        part.streams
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

    companion object {
        const val DEFAULT_TRANSCODE_BITRATE_KBPS = 12_000
        const val MIN_TRANSCODE_BITRATE_KBPS = 500
    }
}
