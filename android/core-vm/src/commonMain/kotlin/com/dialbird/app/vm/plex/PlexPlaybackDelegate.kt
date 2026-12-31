package com.dialbird.app.vm.plex

import com.dialbird.app.PlexOwnership
import com.dialbird.app.PlexTrackMatcher
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.jellyfin.JellyfinMediaSegment
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.DeviceCapabilitySnapshot
import com.dialbird.app.player.SavedSubtitleMode
import com.dialbird.app.player.SavedTrackDescriptor
import com.dialbird.app.player.VodTrackPreferenceEntry
import com.dialbird.app.plex.PlexEndpointRacer
import com.dialbird.app.plex.PlexExternalSubtitle
import com.dialbird.app.plex.PlexMarker
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaPart
import com.dialbird.app.plex.PlexMediaVersion
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.plex.PlexPlaybackPlan
import com.dialbird.app.plex.PlexPlaybackPlanner
import com.dialbird.app.plex.PlexSessionOwner
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.PlexController
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodDownloadManager
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okio.IOException

/**
 * Structured confirmation payload surfaced when the viewer's chosen Plex edition/version is
 * offline and only a different (or legacy ambiguous) offline download exists locally (P01).
 */
data class PlexOfflineAlternatePrompt(
    val ratingKey: String,
    val title: String,
    val requestedPartId: Long?,
    val requestedVersionLabel: String,
    val downloadedDownloadId: String,
    val downloadedPartId: Long?,
    val downloadedVersionLabel: String,
    val downloadedDurationMs: Long,
    val downloadedLanguages: List<String>,
    val downloadedResumePositionMs: Long,
    val isLegacyAmbiguousCopy: Boolean,
    val localPath: String,
)

/**
 * Thrown by [PlexPlaybackDelegate.planPlayback] when the explicitly chosen Plex version is
 * offline and only a different or legacy ambiguous offline copy exists locally (P01).
 * Callers must prompt the viewer and re-invoke `planPlayback` with
 * `allowAlternateOfflineDownloadId = prompt.downloadedDownloadId` only after confirmation,
 * without overwriting the viewer's edition pin.
 */
class PlexOfflineAlternateAvailableException(
    val prompt: PlexOfflineAlternatePrompt,
    message: String,
) : IOException(message)

/**
 * Handles Plex playback planning, SMB direct-path resolution, multi-version part & stream selection,
 * active transcode session tracking, marker conversion, and subtitle search/download.
 */
internal class PlexPlaybackDelegate(
    private val ctx: PlexControllerContext,
    private val router: PlexEndpointRouter,
) {
    private val subtitleWriteLock = Mutex()
    private val subtitleClaims = linkedMapOf<String, Long>()

    fun selectPlaybackPart(item: PlexMediaItem, partId: Long): Boolean {
        val cleanKey = item.ratingKey.trim()
        val state = ctx.ui.value
        if (cleanKey.isEmpty() || !ctx.isPlexModuleEnabled(state) || state.plex.homeSessionLocked ||
            !ctx.allowsCategory(item.librarySectionTitle, state, item.contentRating) ||
            item.selectableVersions.none { it.startPart?.id == partId }
        ) {
            return false
        }
        ctx.recordSelectedPart(cleanKey, partId, explicit = true)
        ctx.applySelectionToDetailItem(ratingKey = cleanKey, partId = partId, audioStreamId = null, subtitleStreamId = null)
        return true
    }

    fun selectedPartIdFor(ratingKey: String): Long? {
        val cleanKey = ratingKey.trim()
        if (cleanKey.isEmpty()) return null
        return synchronized(ctx.transcodeSessionLock) {
            ctx.explicitSelectedPartIds[cleanKey] ?: ctx.selectedPartIdsByRatingKey[cleanKey]
        }
    }

    fun rememberLocalTrackChoice(partId: Long, subtitles: Boolean, streamId: Long?) {
        if (partId <= 0L || (streamId != null && (streamId < 0L || (!subtitles && streamId == 0L)))) return
        synchronized(ctx.transcodeSessionLock) {
            val previous = ctx.selectedStreamsByPartId[partId]
            val audio = if (subtitles) previous?.first else streamId
            val caption = if (subtitles) streamId else previous?.second
            if (audio == null && caption == null) ctx.selectedStreamsByPartId.remove(partId)
            else ctx.putBounded(ctx.selectedStreamsByPartId, partId, audio to caption)
        }
    }

    fun canFindSubtitles(item: PlexMediaItem): Boolean {
        val state = ctx.ui.value
        if (!ctx.isPlexModuleEnabled(state) || state.plex.homeSessionLocked ||
            ControllerAccessPolicy.isMutationBlocked(state) ||
            state.plex.accountScope == null || state.plex.activeBaseUrl.isBlank() ||
            !ctx.allowsCategory(item.librarySectionTitle, state, item.contentRating) ||
            item.ratingKey.toLongOrNull()?.let { it > 0L } != true ||
            !(item.type.equals("movie", true) || item.type.equals("episode", true))
        ) {
            return false
        }
        return state.plex.homeUsers.any { it.uuid == state.plex.activeHomeUserUuid && it.admin && !it.restricted }
    }

    private fun isCurrentOffer(item: PlexMediaItem, offer: PlexController.SubtitleOffer): Boolean =
        offer.session == ctx.plexSessionGen.get() && offer.route == ctx.routeRevision.get() &&
            offer.profile == ctx.ui.value.activeProfile.id && offer.match.ratingKey == item.ratingKey &&
            ctx.clock() - offer.issued in 0L..300_000L && canFindSubtitles(item)

    private suspend fun subtitleAccess(item: PlexMediaItem): Triple<PlexConfig, String, String> {
        val cfg = ctx.secretStore.getPlexConfig()
        val ep = ctx.activeEndpoint ?: error("Plex unavailable")
        check(
            canFindSubtitles(item) && cfg.ownerUserUuid == cfg.activeHomeUserUuid &&
                cfg.serverMachineId.isNotBlank() && ep.machineIdentifier.equals(cfg.serverMachineId, true) &&
                ctx.isUsableRoute(cfg, ep.baseUrl) && !ctx.isPlexSessionLocked(cfg) &&
                PlexOwnership.account(cfg) == ctx.ui.value.plex.accountScope,
        )
        val token = cfg.effectiveTokenForUser(strict = true)
        check(token.isNotBlank())
        return Triple(cfg, ep.baseUrl, token)
    }

    suspend fun findSubtitles(
        item: PlexMediaItem,
        language: String,
        forced: Boolean,
        sdh: Boolean,
    ): List<PlexController.SubtitleOffer> = withContext(ctx.ioDispatcher) {
        val session = ctx.plexSessionGen.get()
        val route = ctx.routeRevision.get()
        val profile = ctx.ui.value.activeProfile.id
        val (cfg, base, token) = subtitleAccess(item)
        ctx.getOrCreateClient().findSubtitles(base, token, cfg.clientIdentifier, item.ratingKey, language, forced, sdh)
            .map { PlexController.SubtitleOffer(it, session, route, profile, ctx.clock()) }
            .filter { isCurrentOffer(item, it) }
    }

    /**
     * One explicit mutation. When the PUT itself fails, abort cleanly and propagate the error
     * without polling or inserting a 5-minute deduplication claim (P2-13).
     */
    suspend fun addSubtitle(
        item: PlexMediaItem,
        partId: Long?,
        offer: PlexController.SubtitleOffer,
    ): Pair<PlexMediaItem, Long> = withContext(ctx.ioDispatcher) {
        subtitleWriteLock.withLock {
            val (cfg, base, token) = subtitleAccess(item)
            val client = ctx.getOrCreateClient()
            suspend fun fresh(): PlexMediaItem {
                check(isCurrentOffer(item, offer))
                val result = client.fetchMetadataDetail(base, token, cfg.clientIdentifier, item.ratingKey, forceRefresh = true)
                check(result != null && result.ratingKey == item.ratingKey && canFindSubtitles(result))
                return result
            }
            val before = fresh()
            val original = if (partId == null) before.primaryPart else before.media.flatMap { it.parts }.singleOrNull { it.id == partId }
            check(original != null && original.id > 0 && isCurrentOffer(item, offer))
            val m = offer.match
            val claim = listOf(
                offer.session,
                m.ratingKey,
                m.provider,
                m.language,
                m.codec,
                m.forced,
                m.hearingImpaired,
                m.title,
            ).joinToString("|")
            subtitleClaims.entries.removeAll { ctx.clock() - it.value > 300_000L }
            check(claim !in subtitleClaims && subtitleClaims.size < 128)
            // P2-13: Do NOT swallow PUT exceptions or record subtitleClaims on failure.
            client.addSubtitle(base, token, cfg.clientIdentifier, m)
            subtitleClaims[claim] = ctx.clock()
            withTimeoutOrNull(12_000L) {
                repeat(12) {
                    delay(650L)
                    val updated = fresh()
                    val part = updated.media.flatMap { it.parts }.singleOrNull { it.id == original.id }
                    val stream = part?.let { m.addedStream(original, it) }
                    if (stream != null && isCurrentOffer(item, offer)) return@withTimeoutOrNull updated to stream.id
                }
                null
            } ?: error("Subtitle unavailable")
        }
    }

    fun markersToMediaSegments(markers: List<PlexMarker>, itemId: String = ""): List<JellyfinMediaSegment> =
        markers.mapNotNull { marker ->
            val segType = when (marker.type.trim().lowercase()) {
                "intro" -> MediaSegmentType.INTRO
                "credits", "outro" -> MediaSegmentType.OUTRO
                "commercial" -> MediaSegmentType.COMMERCIAL
                else -> null
            } ?: return@mapNotNull null
            if (marker.endTimeOffsetMs <= marker.startTimeOffsetMs) return@mapNotNull null
            JellyfinMediaSegment(
                id = if (marker.id != 0L) "plex_${marker.id}" else "plex_${marker.type}_${marker.startTimeOffsetMs}",
                type = segType,
                startMs = marker.startTimeOffsetMs,
                endMs = marker.endTimeOffsetMs,
            )
        }

    fun offlineMarkersToSegments(markersJson: String, itemId: String = ""): List<JellyfinMediaSegment> =
        markersToMediaSegments(decodeOfflineMarkers(markersJson), itemId)

    suspend fun persistSelectedPartStreams(
        partId: Long,
        audioStreamId: Long? = null,
        subtitleStreamId: Long? = null,
        allParts: Boolean = false,
    ): Boolean {
        val state = ctx.ui.value
        if (!ctx.isPlexModuleEnabled(state) ||
            state.plex.homeSessionLocked ||
            ControllerAccessPolicy.isMutationBlocked(state) ||
            partId <= 0L
        ) {
            return false
        }
        val validAudio = audioStreamId?.takeIf { it > 0L }
        val validSub = subtitleStreamId?.takeIf { it >= 0L }
        if (validAudio == null && validSub == null) {
            return false
        }
        ctx.recordSelectedStreams(partId = partId, audioStreamId = validAudio, subtitleStreamId = validSub)
        ctx.applySelectionToDetailItem(ratingKey = null, partId = partId, audioStreamId = validAudio, subtitleStreamId = validSub)
        val pair = router.requireReachableEndpoint() ?: return false
        val (cfg, ep) = pair
        val currentState = ctx.ui.value
        if (!ctx.isPlexModuleEnabled(currentState) ||
            currentState.plex.homeSessionLocked ||
            ControllerAccessPolicy.isMutationBlocked(currentState) ||
            ctx.isPlexSessionLocked(cfg, currentState)
        ) {
            return false
        }
        val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
        if (token.isBlank()) return false
        val plexClient = ctx.getOrCreateClient()
        return withContext(ctx.ioDispatcher) {
            runSuspendCatching {
                plexClient.selectPartStreams(
                    baseUrl = ep.baseUrl,
                    token = token,
                    clientIdentifier = cfg.clientIdentifier,
                    partId = partId,
                    audioStreamId = validAudio,
                    subtitleStreamId = validSub,
                    allParts = allParts,
                    platform = ctx.plexPlatformName(),
                    platformVersion = ctx.plexPlatformVersion(),
                    device = ctx.plexDevice(),
                    deviceName = ctx.plexDeviceName(),
                )
                true
            }.getOrDefault(false)
        }
    }

    private enum class OfflineVersionMatch {
        EXACT_MATCH,
        DIFFERENT_VERSION,
        LEGACY_AMBIGUOUS,
    }

    private fun isSameMediaVersion(
        a: PlexMediaVersion,
        b: PlexMediaVersion,
        chosenPartId: Long?,
    ): Boolean {
        if (a.id > 0L && b.id > 0L) return a.id == b.id
        if (chosenPartId != null && chosenPartId > 0L && a.parts.any { it.id == chosenPartId }) return true
        val aKey = VodDownloadManager.plexVersionKey(a)
        val bKey = VodDownloadManager.plexVersionKey(b)
        if (aKey.isNotEmpty() && bKey.isNotEmpty()) return aKey == bKey
        return a == b
    }

    /**
     * Resolves the specific [PlexMediaVersion] that [row] was downloaded from, distinguishing a
     * media version from constituent parts of a multi-file version. Returns null if the row is a
     * legacy ambiguous copy whose version cannot be identified unambiguously.
     */
    private fun resolveDownloadedVersion(
        row: VodDownloadEntity,
        item: PlexMediaItem,
    ): PlexMediaVersion? {
        if (item.media.isEmpty()) return null
        val recorded = OfflineDownloadMetadataCodec.decode(row.markersJson).plexVersionKey.trim()
        if (recorded.isNotEmpty()) {
            return item.media.firstOrNull { VodDownloadManager.plexVersionKey(it) == recorded }
        }
        if (row.downloadMode != PlexDownloadMode.ORIGINAL.name) {
            VodDownloadManager.plexTranscodeVersion(row, item.media)?.let { return it }
            return if (item.media.size < 2 && !VodDownloadManager.isOtherPlexTranscodeVersion(row)) {
                item.media.singleOrNull()
            } else {
                null
            }
        }
        val source = row.streamRef.substringBefore('?').trim()
        if (source.isNotEmpty()) {
            val matchedByPartKey = item.media.firstOrNull { version ->
                version.parts.any { it.key.isNotBlank() && source.endsWith(it.key.substringBefore('?')) }
            }
            if (matchedByPartKey != null) return matchedByPartKey
            val partIdFromPath = PLEX_PART_PATH_REGEX.find(source)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (partIdFromPath != null && partIdFromPath > 0L) {
                item.media.firstOrNull { version -> version.parts.any { it.id == partIdFromPath } }
                    ?.let { return it }
            }
        }
        return if (item.media.size < 2) item.media.singleOrNull() else null
    }

    /**
     * Classifies whether completed download [row] unambiguously matches the viewer's chosen
     * version/part, belongs to a different edition, or is a legacy ambiguous copy requiring
     * explicit confirmation before offline playback (P01).
     */
    private fun classifyOfflineDownloadMatch(
        row: VodDownloadEntity,
        item: PlexMediaItem,
        chosenPartId: Long?,
        explicitSelection: Boolean,
    ): OfflineVersionMatch {
        val chosenVersion = if (chosenPartId != null && chosenPartId > 0L) {
            item.media.firstOrNull { version -> version.parts.any { it.id == chosenPartId } }
        } else {
            item.primaryMedia
        }
        val recorded = OfflineDownloadMetadataCodec.decode(row.markersJson).plexVersionKey.trim()

        if (chosenVersion != null) {
            val chosenKey = VodDownloadManager.plexVersionKey(chosenVersion)
            if (recorded.isNotEmpty()) {
                return if (chosenKey.isNotEmpty() && recorded == chosenKey) {
                    OfflineVersionMatch.EXACT_MATCH
                } else {
                    OfflineVersionMatch.DIFFERENT_VERSION
                }
            }
            if (row.downloadMode != PlexDownloadMode.ORIGINAL.name) {
                val matched = VodDownloadManager.plexTranscodeVersion(row, item.media)
                if (matched != null) {
                    return if (isSameMediaVersion(matched, chosenVersion, chosenPartId)) {
                        OfflineVersionMatch.EXACT_MATCH
                    } else {
                        OfflineVersionMatch.DIFFERENT_VERSION
                    }
                }
                return if (item.media.size < 2 && !VodDownloadManager.isOtherPlexTranscodeVersion(row)) {
                    OfflineVersionMatch.EXACT_MATCH
                } else {
                    OfflineVersionMatch.LEGACY_AMBIGUOUS
                }
            }
            val source = row.streamRef.substringBefore('?').trim()
            val copied = if (source.isNotEmpty()) {
                item.media.firstOrNull { version ->
                    version.parts.any { it.key.isNotBlank() && source.endsWith(it.key.substringBefore('?')) }
                } ?: PLEX_PART_PATH_REGEX.find(source)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { pid ->
                    item.media.firstOrNull { version -> version.parts.any { it.id == pid } }
                }
            } else {
                null
            }
            if (copied != null) {
                return if (isSameMediaVersion(copied, chosenVersion, chosenPartId)) {
                    OfflineVersionMatch.EXACT_MATCH
                } else {
                    OfflineVersionMatch.DIFFERENT_VERSION
                }
            }
            return if (item.media.size < 2 && !explicitSelection) {
                OfflineVersionMatch.EXACT_MATCH
            } else {
                OfflineVersionMatch.LEGACY_AMBIGUOUS
            }
        }

        // Stale or incomplete metadata where item.media does not list the chosen part.
        if (chosenPartId == null || chosenPartId <= 0L) {
            return if (item.media.size <= 1) OfflineVersionMatch.EXACT_MATCH else OfflineVersionMatch.LEGACY_AMBIGUOUS
        }
        if (recorded.isNotEmpty()) {
            return if (recorded == chosenPartId.toString()) {
                OfflineVersionMatch.EXACT_MATCH
            } else {
                OfflineVersionMatch.DIFFERENT_VERSION
            }
        }
        if (row.downloadMode == PlexDownloadMode.ORIGINAL.name) {
            val source = row.streamRef.substringBefore('?')
            val pathPartId = PLEX_PART_PATH_REGEX.find(source)?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (pathPartId != null && pathPartId > 0L) {
                return if (pathPartId == chosenPartId) {
                    OfflineVersionMatch.EXACT_MATCH
                } else {
                    OfflineVersionMatch.DIFFERENT_VERSION
                }
            }
        }
        return OfflineVersionMatch.LEGACY_AMBIGUOUS
    }

    private fun resolveChosenPartSelection(
        item: PlexMediaItem,
        explicitPartParam: PlexMediaPart?,
    ): Pair<Long?, Boolean> {
        val (explicitSelectedId, rememberedId) = synchronized(ctx.transcodeSessionLock) {
            ctx.explicitSelectedPartIds[item.ratingKey] to ctx.selectedPartIdsByRatingKey[item.ratingKey]
        }
        val paramIsDifferentFromDefaultPrimary = explicitPartParam != null &&
            explicitPartParam.id > 0L &&
            explicitPartParam.id != item.primaryPart?.id

        return when {
            paramIsDifferentFromDefaultPrimary -> explicitPartParam!!.id to true
            explicitSelectedId != null && explicitSelectedId > 0L -> explicitSelectedId to true
            explicitPartParam != null && explicitPartParam.id > 0L -> explicitPartParam.id to false
            rememberedId != null && rememberedId > 0L -> rememberedId to false
            else -> item.primaryPart?.id?.takeIf { it > 0L } to false
        }
    }

    private fun formatVersionLabel(
        version: PlexMediaVersion?,
        partId: Long?,
        downloadMode: String? = null,
    ): String {
        val tokens = buildList {
            if (version != null) {
                if (version.height >= 2160) add("4K")
                else if (version.height > 0) add("${version.height}p")
                if (version.videoCodec.isNotBlank()) add(version.videoCodec.uppercase())
                if (version.container.isNotBlank()) add(version.container.uppercase())
            }
            if (!downloadMode.isNullOrBlank() && downloadMode != PlexDownloadMode.ORIGINAL.name) {
                add(downloadMode.replace('_', ' '))
            }
        }
        if (tokens.isNotEmpty()) return tokens.joinToString(" ")
        return if (partId != null && partId > 0L) "Version #$partId" else "Downloaded copy"
    }

    private suspend fun buildOfflineAlternatePrompt(
        item: PlexMediaItem,
        profileId: String,
        chosenPartId: Long?,
        altDl: VodDownloadEntity,
        altMatch: OfflineVersionMatch,
    ): PlexOfflineAlternatePrompt {
        val requestedVersion = chosenPartId?.takeIf { it > 0L }?.let { pid ->
            item.media.firstOrNull { v -> v.parts.any { it.id == pid } }
        } ?: item.primaryMedia
        val downloadedVersion = resolveDownloadedVersion(altDl, item)
        val downloadedPartId = downloadedVersion?.startPart?.id
        val isLegacy = altMatch == OfflineVersionMatch.LEGACY_AMBIGUOUS
        val downloadedDurationMs = downloadedVersion?.parts?.sumOf { it.durationMs }?.takeIf { it > 0L }
            ?: item.durationMs.coerceAtLeast(0L)
        val streamLanguages = downloadedVersion?.parts
            ?.flatMap { it.streams }
            ?.filter { it.isAudio || it.isSubtitle }
            ?.mapNotNull { st ->
                st.language.trim().ifBlank { st.languageCode.trim().ifBlank { st.displayTitle.trim() } }
                    .takeIf { it.isNotEmpty() }
            }
            .orEmpty()
        val sidecarLanguages = decodeOfflineSidecars(altDl.subtitleSidecarsJson)
            .mapNotNull { sub ->
                sub.language.trim().ifBlank { sub.languageCode.trim().ifBlank { sub.displayTitle.trim() } }
                    .takeIf { it.isNotEmpty() }
            }
        val languages = (streamLanguages + sidecarLanguages).distinct()
        val resumeMs = loadOfflineDownloadResumeMs(
            downloadId = altDl.downloadId,
            profileId = profileId,
            fallbackDurationMs = downloadedDurationMs,
        )
        return PlexOfflineAlternatePrompt(
            ratingKey = item.ratingKey,
            title = item.title,
            requestedPartId = chosenPartId,
            requestedVersionLabel = formatVersionLabel(requestedVersion, chosenPartId),
            downloadedDownloadId = altDl.downloadId,
            downloadedPartId = downloadedPartId,
            downloadedVersionLabel = if (isLegacy) {
                "Legacy downloaded copy"
            } else {
                formatVersionLabel(downloadedVersion, downloadedPartId, altDl.downloadMode)
            },
            downloadedDurationMs = downloadedDurationMs,
            downloadedLanguages = languages,
            downloadedResumePositionMs = resumeMs,
            isLegacyAmbiguousCopy = isLegacy,
            localPath = altDl.localPath,
        )
    }

    private suspend fun loadOfflineDownloadResumeMs(
        downloadId: String,
        profileId: String,
        fallbackDurationMs: Long,
    ): Long = withContext(ctx.ioDispatcher) {
        runSuspendCatching {
            val saved = ctx.db.playbackProgressDao()
                .getByKey(PlaybackProgressEntity.buildKey("offline_vod", downloadId), profileId)
            val pos = saved?.positionMs?.coerceAtLeast(0L) ?: 0L
            if (pos < 5_000L) return@runSuspendCatching 0L
            val effDur = saved?.durationMs?.takeIf { it > 0L } ?: fallbackDurationMs.coerceAtLeast(0L)
            val watchedPct = ctx.ui.value.watchedThresholdPercent
            if (effDur > 0L && UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(pos, effDur, watchedPct)) {
                0L
            } else {
                pos
            }
        }.getOrDefault(0L)
    }

    private fun alternateExceptionFor(prompt: PlexOfflineAlternatePrompt): PlexOfflineAlternateAvailableException {
        val message = if (prompt.isLegacyAmbiguousCopy) {
            "${prompt.requestedVersionLabel} is offline. Confirm playing downloaded copy for ${prompt.title}."
        } else {
            "${prompt.requestedVersionLabel} is offline. Play downloaded ${prompt.downloadedVersionLabel}?"
        }
        return PlexOfflineAlternateAvailableException(prompt = prompt, message = message)
    }

    private fun resolveTargetPart(
        item: PlexMediaItem,
        resolvedItem: PlexMediaItem,
        explicitPartParam: PlexMediaPart?,
    ): PlexMediaPart? {
        val allResolvedParts = resolvedItem.media.asSequence().flatMap { it.parts.asSequence() }.toList()
        val (explicitSelectedId, rememberedId) = synchronized(ctx.transcodeSessionLock) {
            ctx.explicitSelectedPartIds[item.ratingKey] to ctx.selectedPartIdsByRatingKey[item.ratingKey]
        }
        val paramIsDifferentFromDefaultPrimary = explicitPartParam != null &&
            (explicitPartParam.id <= 0L || explicitPartParam.id != item.primaryPart?.id)

        val chosenId = when {
            paramIsDifferentFromDefaultPrimary -> explicitPartParam!!.id
            explicitSelectedId != null -> explicitSelectedId
            explicitPartParam != null -> explicitPartParam.id
            rememberedId != null -> rememberedId
            else -> null
        }
        if (chosenId != null && chosenId > 0L) {
            allResolvedParts.firstOrNull { it.id == chosenId }?.let { return it }
        }
        if (explicitPartParam != null) {
            if (explicitPartParam.key.isNotBlank()) {
                allResolvedParts.firstOrNull { it.key == explicitPartParam.key }?.let { return it }
            }
            return explicitPartParam
        }
        return resolvedItem.primaryPart
    }

    fun cancelPendingPlaybackPlan() {
        ctx.plexPlaybackPlanGen.incrementAndGet()
        ctx.plexPlaybackPlanJob?.cancel()
        ctx.plexPlaybackPlanJob = null
    }

    suspend fun planPlayback(
        item: PlexMediaItem,
        part: PlexMediaPart? = null,
        modeOverride: PlexPlaybackMode? = null,
        selectedAudioStreamId: Long? = null,
        selectedSubtitleStreamId: Long? = null,
        canDirectPlay: Boolean = true,
        registerActiveSession: Boolean = true,
        deviceCapabilities: DeviceCapabilitySnapshot? = null,
        ffmpegAudioAvailable: Boolean = true,
        positionForItem: ((PlexMediaItem) -> Long?)? = null,
        savedTracks: VodTrackPreferenceEntry? = null,
        automaticSubtitles: Boolean = false,
        previousPart: PlexMediaPart? = null,
        ignoreOffline: Boolean = false,
        allowAlternateOfflineDownloadId: String? = null,
    ): Pair<PlexMediaItem, PlexPlaybackPlan> {
        val cfg = withContext(ctx.ioDispatcher) { ctx.secretStore.getPlexConfig() }
        val profileId = ctx.ui.value.activeProfile.id
        val owner = PlexSessionOwner(
            profileId = profileId,
            homeUserUuid = cfg.activeHomeUserUuid.trim(),
            serverMachineId = ctx.serverMachineId(cfg),
        )
        // P01: Resolve explicit edition/part selection BEFORE checking endpoint reachability so
        // disconnecting never silently substitutes a downloaded copy of another edition.
        val (chosenPartId, hasExplicitSelection) = resolveChosenPartSelection(item, part)
        val cleanAlternateId = allowAlternateOfflineDownloadId?.trim()?.takeIf { it.isNotEmpty() }

        val scopedOfflineDownloads: List<VodDownloadEntity> = if (ignoreOffline && cleanAlternateId == null) {
            emptyList()
        } else {
            withContext(ctx.ioDispatcher) {
                val kinds = if (item.type.equals("episode", ignoreCase = true) || item.grandparentRatingKey.isNotBlank()) {
                    listOf("plex_episode", "plex_movie")
                } else {
                    listOf("plex_movie", "plex_episode")
                }
                kinds.flatMap { k ->
                    ctx.db.vodDownloadDao().findAllByItem(k, item.ratingKey, profileId)
                        .asSequence()
                        .filter { it.status == VodDownloadEntity.STATUS_COMPLETED && it.localPath.isNotBlank() }
                        .mapNotNull(ctx.resolveOfflineDownload)
                        .filter { candidate ->
                            VodDownloadManager.findScopedPlexDownload(
                                candidates = listOf(candidate),
                                serverMachineId = cfg.serverMachineId,
                                plexUserUuid = cfg.activeHomeUserUuid,
                            ) != null
                        }
                        .toList()
                }
            }
        }

        val plexClient = ctx.getOrCreateClient()
        val planner = PlexPlaybackPlanner(plexClient)

        suspend fun buildOfflinePlanResult(
            offlineDl: VodDownloadEntity,
            isConfirmedAlternate: Boolean,
        ): Pair<PlexMediaItem, PlexPlaybackPlan> {
            val sidecars = decodeOfflineSidecars(offlineDl.subtitleSidecarsJson)
            val offlineMarkers = decodeOfflineMarkers(offlineDl.markersJson)
            val mergedItem = if (item.markers.isEmpty() && offlineMarkers.isNotEmpty()) {
                item.copy(markers = offlineMarkers)
            } else {
                item
            }
            val downloadedVersion = if (isConfirmedAlternate) {
                resolveDownloadedVersion(offlineDl, mergedItem)
            } else {
                null
            }
            val offlinePart = if (isConfirmedAlternate) {
                // Bind the confirmed alternate copy to its own version/part rather than the pinned edition.
                downloadedVersion?.startPart ?: mergedItem.primaryPart
            } else {
                resolveTargetPart(item, mergedItem, part)
            }
            val downloadedDurationMs = if (isConfirmedAlternate) {
                downloadedVersion?.parts?.sumOf { it.durationMs }?.takeIf { it > 0L }
                    ?: offlinePart?.durationMs?.takeIf { it > 0L }
                    ?: mergedItem.durationMs.coerceAtLeast(0L)
            } else {
                mergedItem.durationMs
            }
            val confirmedAlternateResumeMs = if (isConfirmedAlternate) {
                loadOfflineDownloadResumeMs(
                    downloadId = offlineDl.downloadId,
                    profileId = profileId,
                    fallbackDurationMs = downloadedDurationMs,
                )
            } else {
                mergedItem.viewOffsetMs
            }
            if (registerActiveSession && offlinePart != null && offlinePart.id > 0L) {
                // P01: Never overwrite explicitSelectedPartIds (or tracked part) when confirming an alternate copy.
                if (!isConfirmedAlternate) {
                    ctx.recordSelectedPart(mergedItem.ratingKey, offlinePart.id, explicit = false)
                }
                ctx.recordSelectedStreams(offlinePart.id, selectedAudioStreamId, selectedSubtitleStreamId)
            }
            val (rememberedAudio, rememberedSub) = synchronized(ctx.transcodeSessionLock) {
                offlinePart?.id?.takeIf { it > 0L }?.let { ctx.selectedStreamsByPartId[it] } ?: (null to null)
            }
            val effAudio = selectedAudioStreamId ?: rememberedAudio
            val effSub = if (automaticSubtitles) null else selectedSubtitleStreamId ?: rememberedSub
            val plan = planner.planPlayback(
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                config = cfg,
                item = mergedItem,
                part = offlinePart,
                route = ctx.activeEndpoint,
                modeOverride = modeOverride,
                localOfflinePath = offlineDl.localPath,
                offlineExternalSubtitles = sidecars,
                selectedAudioStreamId = effAudio,
                selectedSubtitleStreamId = effSub,
                subtitlePolicy = ctx.ui.value.plexSubtitlePolicy,
                canDirectPlay = true,
                userUuid = cfg.activeHomeUserUuid.takeIf { it.isNotBlank() },
                platform = ctx.plexPlatformName(),
                platformVersion = ctx.plexPlatformVersion(),
                device = ctx.plexDevice(),
                deviceName = ctx.plexDeviceName(),
            )
            if (registerActiveSession) {
                ctx.rememberPlaybackId(plan.sessionIdentifier, plan.playbackId)
                val prevTranscode = ctx.replaceActiveTranscodeSession(null)
                if (prevTranscode != null) {
                    withContext(ctx.ioDispatcher) { ctx.stopTranscodeSessionBestEffort(plexClient, prevTranscode) }
                }
            }
            val selectedOfflineItem = if (offlinePart != null && offlinePart.id > 0L) {
                ctx.applySelectionToMediaItem(mergedItem, offlinePart.id, effAudio, effSub)
            } else {
                mergedItem
            }
            // P01: Bind confirmed alternate offline copies to their own duration and saved resume position
            // so the original pinned edition's viewOffsetMs or duration never leaks into playback/progress.
            val updatedOfflineItem = if (isConfirmedAlternate) {
                selectedOfflineItem.copy(
                    durationMs = downloadedDurationMs,
                    viewOffsetMs = confirmedAlternateResumeMs,
                )
            } else {
                selectedOfflineItem
            }
            return updatedOfflineItem to plan.copy(
                activePartId = offlinePart?.id,
                automaticSubtitles = automaticSubtitles,
                owner = owner,
            )
        }

        if (cleanAlternateId != null) {
            val confirmedDl = scopedOfflineDownloads.firstOrNull { it.downloadId == cleanAlternateId }
                ?: throw IOException("Requested offline download is no longer available")
            return buildOfflinePlanResult(confirmedDl, isConfirmedAlternate = true)
        }

        var alternateCandidate: Pair<VodDownloadEntity, OfflineVersionMatch>? = null
        if (!ignoreOffline && scopedOfflineDownloads.isNotEmpty()) {
            val classified = scopedOfflineDownloads.map { dl ->
                dl to classifyOfflineDownloadMatch(dl, item, chosenPartId, hasExplicitSelection)
            }
            val exactMatch = classified.firstOrNull { it.second == OfflineVersionMatch.EXACT_MATCH }?.first
            if (exactMatch != null) {
                return buildOfflinePlanResult(exactMatch, isConfirmedAlternate = false)
            }
            alternateCandidate = classified.firstOrNull { it.second == OfflineVersionMatch.DIFFERENT_VERSION }
                ?: classified.firstOrNull { it.second == OfflineVersionMatch.LEGACY_AMBIGUOUS }
            if (alternateCandidate != null) {
                val activeReachableEndpoint = ctx.activeEndpoint?.takeIf { ctx.isUsableRoute(cfg, it.baseUrl) }
                if (activeReachableEndpoint == null) {
                    val prompt = buildOfflineAlternatePrompt(
                        item = item,
                        profileId = profileId,
                        chosenPartId = chosenPartId,
                        altDl = alternateCandidate.first,
                        altMatch = alternateCandidate.second,
                    )
                    throw alternateExceptionFor(prompt)
                }
            }
        }

        if (!cfg.isConfigured) {
            throw IllegalStateException(ctx.str(VmStringKey.PLEX_NOT_CONNECTED))
        }
        val initialRoute = router.currentRoute()
            ?.takeIf { ctx.isUsableRoute(cfg, it.baseUrl) }
            ?: run {
                if (alternateCandidate != null) {
                    val prompt = buildOfflineAlternatePrompt(
                        item = item,
                        profileId = profileId,
                        chosenPartId = chosenPartId,
                        altDl = alternateCandidate.first,
                        altMatch = alternateCandidate.second,
                    )
                    throw alternateExceptionFor(prompt)
                }
                throw IllegalStateException(ctx.str(VmStringKey.PLEX_ENDPOINT_UNREACHABLE))
            }
        val token = cfg.effectiveTokenForUser(strict = cfg.hasTrackedHomeUsers)
        if (token.isBlank()) {
            throw IllegalStateException(ctx.str(VmStringKey.PLEX_ERR_HOME_SWITCH_FAILED))
        }
        val (baseRoute, resolvedItem) = if (item.primaryPart == null || item.markers.isEmpty()) {
            withContext(ctx.ioDispatcher) {
                val (usedRoute, fetched) = runSuspendCatching {
                    router.executeWithRouteRetry(initialRoute) { activeEp ->
                        plexClient.fetchMetadataDetail(
                            baseUrl = activeEp.baseUrl,
                            token = token,
                            clientIdentifier = cfg.clientIdentifier,
                            ratingKey = item.ratingKey,
                            forceRefresh = false,
                        )
                    }
                }.getOrElse { initialRoute to null }
                val merged = when {
                    fetched == null -> item
                    fetched.media.isEmpty() && item.media.isNotEmpty() -> fetched.copy(media = item.media)
                    else -> fetched
                }
                usedRoute to merged
            }
        } else {
            initialRoute to item
        }
        val selected = resolveTargetPart(item, resolvedItem, part)
        val span = PlexPartSpan.resolve(resolvedItem, selected, positionForItem?.invoke(resolvedItem))
        val targetPart = if (span == null) selected else resolvedItem.media.asSequence()
            .flatMap { it.parts.asSequence() }.first { it.id == span.partId }
        if (registerActiveSession && targetPart != null && targetPart.id > 0L) {
            val partDiffersFromPrimary = part != null && part.id > 0L && part.id != item.primaryPart?.id
            ctx.recordSelectedPart(resolvedItem.ratingKey, targetPart.id, explicit = partDiffersFromPrimary)
        }
        val (rememberedAudio, rememberedSub) = synchronized(ctx.transcodeSessionLock) {
            targetPart?.id?.takeIf { it > 0L }?.let { ctx.selectedStreamsByPartId[it] } ?: (null to null)
        }
        val matcher = PlexTrackMatcher
        fun mapped(id: Long?, subtitles: Boolean): Long? {
            if (id == null || id == 0L) return id
            val source = previousPart ?: selected
            if (source?.id == targetPart?.id) return id
            val stream = source?.streams?.firstOrNull { it.id == id } ?: return null
            val d = matcher.descriptor(stream)
            return matcher.rematch(
                targetPart,
                SavedTrackDescriptor(
                    language = d.language,
                    label = d.label,
                    channelCount = d.channelCount,
                    isForced = d.isForced,
                    isHearingImpaired = d.isHearingImpaired,
                ),
                subtitles,
            )
        }
        val mappedExplicitAudio = mapped(selectedAudioStreamId, false)
        val mappedExplicitSub = if (automaticSubtitles) null else mapped(selectedSubtitleStreamId, true)
        val effAudio = mappedExplicitAudio ?: rememberedAudio
            ?: matcher.rematch(targetPart, savedTracks?.audio, false)
        val effSub = if (automaticSubtitles) null else mappedExplicitSub ?: rememberedSub
            ?: if (savedTracks?.subtitleMode == SavedSubtitleMode.OFF) 0L
            else matcher.rematch(targetPart, savedTracks?.subtitle, true)
        val hasExplicitStreamChange = registerActiveSession && ((mappedExplicitAudio != null && mappedExplicitAudio > 0L) ||
            (mappedExplicitSub != null && mappedExplicitSub >= 0L))
        if (hasExplicitStreamChange && targetPart != null && targetPart.id > 0L) {
            ctx.recordSelectedStreams(targetPart.id, mappedExplicitAudio, mappedExplicitSub)
            withContext(ctx.ioDispatcher) {
                runSuspendCatching {
                    plexClient.selectPartStreams(
                        baseUrl = baseRoute.baseUrl,
                        token = token,
                        clientIdentifier = cfg.clientIdentifier,
                        partId = targetPart.id,
                        audioStreamId = mappedExplicitAudio?.takeIf { it > 0L },
                        subtitleStreamId = mappedExplicitSub?.takeIf { it >= 0L },
                        allParts = false,
                        platform = ctx.plexPlatformName(),
                        platformVersion = ctx.plexPlatformVersion(),
                        device = ctx.plexDevice(),
                        deviceName = ctx.plexDeviceName(),
                    )
                }
            }
        }
        // The share login goes only to an address the user signed in with, not to one from Plex's directory.
        val effectiveRoute = if (baseRoute.tier == PlexRouteTier.LAN_HTTP &&
            !baseRoute.fromDirectory &&
            cfg.allowSmbDirectPath &&
            targetPart != null &&
            targetPart.file.isNotBlank()
        ) {
            val smbTarget = PlexEndpointRacer.resolveSmbTarget(cfg, baseRoute.baseUrl, targetPart.file)
            if (smbTarget != null && withContext(ctx.ioDispatcher) {
                    runSuspendCatching { ctx.platform.probeSmbShare(cfg, smbTarget.host, smbTarget.share, smbTarget.relativePath) }
                        .getOrDefault(false)
                }
            ) {
                baseRoute.copy(
                    tier = PlexRouteTier.LAN_SMB,
                    smbPath = smbTarget.plexSmbUri,
                    smbShare = smbTarget.share,
                    smbRelativePath = smbTarget.relativePath,
                )
            } else {
                baseRoute
            }
        } else {
            baseRoute
        }

        val plan = withContext(ctx.ioDispatcher) {
            planner.planPlayback(
                deviceCapabilities = deviceCapabilities,
                ffmpegAudioAvailable = ffmpegAudioAvailable,
                config = cfg,
                item = resolvedItem,
                part = targetPart,
                route = effectiveRoute,
                modeOverride = modeOverride,
                selectedAudioStreamId = effAudio,
                selectedSubtitleStreamId = effSub,
                subtitlePolicy = ctx.ui.value.plexSubtitlePolicy,
                canDirectPlay = canDirectPlay,
                userUuid = cfg.activeHomeUserUuid.takeIf { it.isNotBlank() },
                platform = ctx.plexPlatformName(),
                platformVersion = ctx.plexPlatformVersion(),
                device = ctx.plexDevice(),
                deviceName = ctx.plexDeviceName(),
            )
        }
        if (registerActiveSession) {
            ctx.rememberPlaybackId(plan.sessionIdentifier, plan.playbackId)
            val nextTranscodeSession = if ((plan.isDirectStream || plan.isTranscode) &&
                !plan.isOffline &&
                plan.sessionIdentifier.isNotBlank() &&
                plan.apiBaseUrl.isNotBlank()
            ) {
                PlexControllerContext.ActiveTranscodeSession(
                    sessionIdentifier = plan.sessionIdentifier,
                    baseUrl = plan.apiBaseUrl,
                    token = plan.token.ifBlank { token },
                    clientIdentifier = cfg.clientIdentifier,
                    playbackId = plan.playbackId,
                )
            } else {
                null
            }
            val prevTranscode = ctx.replaceActiveTranscodeSession(nextTranscodeSession)
            if (prevTranscode != null) {
                withContext(ctx.ioDispatcher) { ctx.stopTranscodeSessionBestEffort(plexClient, prevTranscode) }
            }
        }
        val finalItem = if (targetPart != null && targetPart.id > 0L) {
            ctx.applySelectionToMediaItem(resolvedItem, targetPart.id, effAudio, effSub)
        } else {
            resolvedItem
        }
        return finalItem to plan.copy(
            partSpan = span,
            activePartId = targetPart?.id,
            clientIdentifier = cfg.clientIdentifier,
            automaticSubtitles = automaticSubtitles,
            owner = owner,
        )
    }

    fun settlePlayback(plan: PlexPlaybackPlan, accept: Boolean, audioPick: Long?, subtitlePick: Long?) {
        val next = if (!plan.isOffline && (plan.isDirectStream || plan.isTranscode)) {
            PlexControllerContext.ActiveTranscodeSession(
                plan.sessionIdentifier,
                plan.apiBaseUrl,
                plan.token,
                plan.clientIdentifier,
                plan.playbackId,
            )
        } else {
            null
        }
        val retired = if (accept) ctx.replaceActiveTranscodeSession(next) else next
        if (retired != null) {
            ctx.scope.launch(ctx.ioDispatcher) { ctx.stopTranscodeSessionBestEffort(ctx.getOrCreateClient(), retired) }
        }
        if (!accept) return
        ctx.rememberPlaybackId(plan.sessionIdentifier, plan.playbackId)
        val partId = plan.activePartId ?: return
        ctx.recordSelectedPart(plan.ratingKey, partId, explicit = false)
        if (plan.automaticSubtitles) rememberLocalTrackChoice(partId, true, null)
        if (audioPick != null || subtitlePick != null) {
            ctx.recordSelectedStreams(partId, audioPick, subtitlePick)
            if (plan.isOffline) return
            val generation = ctx.plexSessionGen.get()
            ctx.scope.launch(ctx.ioDispatcher) {
                val curState = ctx.ui.value
                if (generation != ctx.plexSessionGen.get() ||
                    curState.plex.homeSessionLocked ||
                    ControllerAccessPolicy.isMutationBlocked(curState) ||
                    !ctx.isPlexModuleEnabled(curState)
                ) return@launch
                runSuspendCatching {
                    ctx.getOrCreateClient().selectPartStreams(
                        baseUrl = plan.apiBaseUrl,
                        token = plan.token,
                        clientIdentifier = plan.clientIdentifier,
                        partId = partId,
                        audioStreamId = audioPick,
                        subtitleStreamId = subtitlePick,
                        allParts = false,
                        platform = ctx.plexPlatformName(),
                        platformVersion = ctx.plexPlatformVersion(),
                        device = ctx.plexDevice(),
                        deviceName = ctx.plexDeviceName(),
                    )
                }
            }
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val PLEX_PART_PATH_REGEX = Regex("/library/parts/(\\d+)/")

        internal fun decodeOfflineSidecars(rawJson: String): List<PlexExternalSubtitle> {
            val clean = rawJson.trim()
            if (clean.isEmpty() || clean == "[]") return emptyList()
            return runCatching {
                json.decodeFromString<List<PlexExternalSubtitle>>(clean)
            }.getOrDefault(emptyList())
        }

        private fun decodeOfflineMarkers(rawJson: String): List<PlexMarker> =
            OfflineDownloadMetadataCodec.decodeMarkers(rawJson)
    }
}
