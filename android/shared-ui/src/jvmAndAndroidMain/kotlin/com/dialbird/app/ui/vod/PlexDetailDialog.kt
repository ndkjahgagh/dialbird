package com.dialbird.app.ui.vod

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.PlexOwnership
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.PlexDownloadMode
import com.dialbird.app.data.config.PlexPlaybackMode
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.PlexDownloadRuleEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.plex.PLEX_CONTINUE_WATCHING_HUB_ID
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexDownloadSizing
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.plex.PlexMediaStream
import com.dialbird.app.plex.PlexPartSpan
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdChevronGlyph
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import com.dialbird.app.ui.settings.followEditorFocus
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.plex.PlexOfflineAlternatePrompt
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

internal fun plexDetailArtworkCacheKey(plex: PlexUiState, item: PlexMediaItem): String {
    val path = item.thumb.ifBlank { item.parentThumb }.ifBlank { item.grandparentThumb }
    return PlexOwnership.artwork(plex, item, path, PLEX_POSTER_RENDITION)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlexDetailDialog(
    viewModel: DialbirdStore,
    item: PlexMediaItem,
    state: MainUiState,
    imageLoader: ImageLoader,
    retryGeneration: Int,
    onLoadChildren: (String) -> Unit,
    onPlay: (
        item: PlexMediaItem,
        nextEp: PlexMediaItem?,
        queue: List<PlexMediaItem>,
        startOver: Boolean,
        modeOverride: PlexPlaybackMode?,
        audioId: Long?,
        subId: Long?,
        automaticSubtitles: Boolean,
    ) -> Unit,
    onDownload: (PlexMediaItem, PlexDownloadMode) -> Unit,
    onToggleWatched: (suspend (PlexMediaItem, Boolean) -> Boolean)? = null,
    onToggleSmartRule: (PlexDownloadRuleEntity?, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val plex = state.plex
    val isShowOrSeason = item.type.equals("show", ignoreCase = true) ||
        item.type.equals("season", ignoreCase = true)
    val children = plex.detailChildren
    val threshold = state.watchedThresholdPercent
    val originalTarget = remember(item, children, plex.hubs, threshold) {
        val continuing = plex.hubs.firstOrNull { it.hubIdentifier == PLEX_CONTINUE_WATCHING_HUB_ID }?.items.orEmpty()
        plexDetailTarget(item, children, continuing, threshold)
    }
    val visibleChildren = remember(children) {
        children.filter { it.type.equals("season", true) || it.isPlayableEpisode() }.distinctBy { it.ratingKey }
    }
    val episodes = remember(visibleChildren) { visibleChildren.filter { it.isPlayableEpisode() } }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val activeLocale = rememberActiveDialbirdLocale()
    var refreshed by remember(originalTarget?.ratingKey, plex.sessionRevision) { mutableStateOf<PlexMediaItem?>(null) }
    var refreshedAtWatchedState by remember(originalTarget?.ratingKey, plex.sessionRevision) {
        mutableStateOf<Triple<Int, Long, Int>?>(null)
    }
    val originalWatchedState = originalTarget?.let { Triple(it.viewCount, it.viewOffsetMs, it.viewedLeafCount) }
    val loadedTarget = refreshed?.let { r ->
        if (originalTarget != null &&
            originalTarget.ratingKey == r.ratingKey &&
            refreshedAtWatchedState != null &&
            originalWatchedState != refreshedAtWatchedState
        ) {
            r.copy(
                viewCount = originalTarget.viewCount,
                viewOffsetMs = originalTarget.viewOffsetMs,
                viewedLeafCount = originalTarget.viewedLeafCount,
            )
        } else {
            r
        }
    } ?: originalTarget
    // A reload marks the server's default version again, so the viewer's choice is applied on top of it.
    var chosenPartId by remember(loadedTarget?.ratingKey, plex.sessionRevision) {
        mutableStateOf(loadedTarget?.let { viewModel.plexController.selectedPartIdFor(it.ratingKey) })
    }
    var versionRefused by remember(loadedTarget?.ratingKey, plex.sessionRevision) { mutableStateOf(false) }
    val playableTarget = remember(loadedTarget, chosenPartId) {
        chosenPartId?.let { loadedTarget?.withSelectedVersion(it) } ?: loadedTarget
    }
    val mbpsUnitPattern = stringResource(Res.string.settings_unit_mbps_fmt, "\u0000")
    val formatMbps: (String) -> String = remember(mbpsUnitPattern, isRtl) {
        { value -> LocaleFormatters.isolateLtr(mbpsUnitPattern.replace("\u0000", value), isRtl) }
    }
    val versions = remember(playableTarget, activeLocale, formatMbps) {
        playableTarget?.let { plexVersionChoices(it, activeLocale, formatMbps) }.orEmpty()
    }
    // Track ids belong to one file and mean nothing in another version.
    val targetPartId = playableTarget?.primaryPart?.id
    val streams = playableTarget?.primaryPart?.streams.orEmpty()
    val audioStreams = remember(streams) { streams.filter { it.isAudio } }
    val subtitleStreams = remember(streams) { streams.filter { it.isSubtitle } }

    var selectedAudioId by remember(playableTarget?.ratingKey, targetPartId, plex.sessionRevision) {
        mutableStateOf<Long?>(null)
    }
    // Intentional (R-3): automaticSubtitles starts false with selectedSubId = null so saved subtitle preferences
    // stay preserved on default Play; explicitly clicking "Auto" sets automaticSubtitles = true to reset them.
    var automaticSubtitles by remember(playableTarget?.ratingKey, targetPartId, plex.sessionRevision) { mutableStateOf(false) }
    var selectedSubId by remember(playableTarget?.ratingKey, targetPartId, plex.sessionRevision) {
        mutableStateOf<Long?>(null)
    }
    var selectedMode by remember(item.ratingKey, plex.preferredPlaybackMode) {
        mutableStateOf(plex.preferredPlaybackMode)
    }
    var showPlaybackOptions by remember(item.ratingKey) { mutableStateOf(false) }
    var showDownloadQualities by remember(playableTarget?.ratingKey) { mutableStateOf(false) }
    var confirmMarkWatchedTarget by remember(item.ratingKey) { mutableStateOf<Pair<PlexMediaItem, Boolean>?>(null) }
    var markWatchedBusy by remember(item.ratingKey) { mutableStateOf(false) }
    var markWatchedFailed by remember(item.ratingKey) { mutableStateOf(false) }
    var restoreMarkWatchedFocus by remember(item.ratingKey) { mutableStateOf(false) }
    val actionScope = rememberCoroutineScope()
    val primaryActionFocus = remember { FocusRequester() }
    val markWatchedFocus = remember(item.ratingKey) { FocusRequester() }
    val listState = rememberLazyListState()
    val drillFocus = remember { FocusRequester() }
    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmMarkWatchedTarget != null,
        restoreTarget = markWatchedFocus,
        fallbackTarget = primaryActionFocus,
        enabled = state.isTvDevice && !markWatchedBusy,
    )
    LaunchedEffect(markWatchedBusy, state.isTvDevice) {
        if (!markWatchedBusy && restoreMarkWatchedFocus) {
            restoreMarkWatchedFocus = false
            if (state.isTvDevice) {
                withFrameNanos { }
                if (!markWatchedFocus.requestFocusSafely()) {
                    primaryActionFocus.requestFocusSafely()
                }
            }
        }
    }
    val inSeason = item.type.equals("show", ignoreCase = true) &&
        visibleChildren.isNotEmpty() &&
        visibleChildren.first().isPlayableEpisode()
    var pendingDrillIsEpisode by remember(item.ratingKey, plex.sessionRevision) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(pendingDrillIsEpisode, plex.isLoadingDetail, visibleChildren, plex.errorMessage) {
        val targetIsEpisode = pendingDrillIsEpisode ?: return@LaunchedEffect
        if (plex.isLoadingDetail) return@LaunchedEffect
        if (plex.errorMessage != null) {
            pendingDrillIsEpisode = null
            primaryActionFocus.requestFocusSafely()
            return@LaunchedEffect
        }
        // The click, loading flag and new children can arrive in three different
        // snapshots. The preceding row must not consume the pending focus.
        if (visibleChildren.firstOrNull()?.isPlayableEpisode() != targetIsEpisode) return@LaunchedEffect
        withFrameNanos { }
        val childStart = listState.layoutInfo.totalItemsCount - visibleChildren.size
        if (childStart >= 0) listState.scrollToItem(childStart)
        repeat(3) {
            withFrameNanos { }
            if (drillFocus.requestFocusSafely()) {
                pendingDrillIsEpisode = null
                return@LaunchedEffect
            }
        }
        primaryActionFocus.requestFocusSafely()
        pendingDrillIsEpisode = null
    }
    val hasPrimaryFocusTarget = playableTarget != null || (isShowOrSeason && visibleChildren.isNotEmpty())

    fun play(target: PlexMediaItem, restart: Boolean = false) {
        val shown = playableTarget?.takeIf { it.ratingKey == target.ratingKey }
        val selected = shown != null
        val index = episodes.indexOfFirst { it.ratingKey == target.ratingKey }
        val next = if (index >= 0) episodes.getOrNull(index + 1) else null
        onPlay(
            shown ?: target, next, if (index >= 0) episodes else emptyList(), restart, selectedMode,
            if (selected) selectedAudioId else null,
            if (selected) selectedSubId else null,
            selected && automaticSubtitles && selectedSubId == null,
        )
    }

    val badges = remember(playableTarget, activeLocale, formatMbps) {
        playableTarget?.let { plexFormatBadges(it, activeLocale, formatMbps) }.orEmpty()
    }
    val seriesKey = when {
        item.type.equals("show", ignoreCase = true) -> item.ratingKey
        item.grandparentRatingKey.isNotBlank() -> item.grandparentRatingKey
        item.parentRatingKey.isNotBlank() && item.type.equals("season", ignoreCase = true) -> item.parentRatingKey
        else -> ""
    }
    val seriesTitle = when {
        item.type.equals("show", ignoreCase = true) -> item.title
        item.grandparentTitle.isNotBlank() -> item.grandparentTitle
        item.parentTitle.isNotBlank() && item.type.equals("season", ignoreCase = true) -> item.parentTitle
        else -> item.title
    }
    val existingRule = remember(plex.smartRules, seriesKey, plex.serverMachineId) {
        if (seriesKey.isBlank()) null
        else plex.smartRules.firstOrNull {
            it.seriesRatingKey == seriesKey &&
                (plex.serverMachineId.isBlank() || it.serverMachineId == plex.serverMachineId)
        }
    }
    val hideHeaderSummary = state.hideUnstartedEpisodeSpoilers &&
        item.type.equals("episode", ignoreCase = true) && !item.isWatched && item.viewOffsetMs <= 0L
    val artworkPath = item.thumb.ifBlank { item.parentThumb }.ifBlank { item.grandparentThumb }
    val detailArtworkKey = remember(
        plex.artworkScope,
        plex.artworkProfileId,
        plex.activeHomeUserUuid,
        plex.serverMachineId,
        plex.sessionRevision,
        item.ratingKey,
        artworkPath,
    ) {
        plexDetailArtworkCacheKey(plex, item)
    }

    AdaptiveDialogScaffold(
        title = item.title,
        onDismissRequest = onDismiss,
        maxWidth = 760.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryFocusTarget },
        autoFocusCloseOnTv = !hasPrimaryFocusTarget,
    ) {
        // PU-R3: Measure dialog body bounds once outside LazyColumn instead of using BoxWithConstraints inside an item.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp),
        ) {
            val dialogBodyWidth = maxWidth
            val dialogBodyHeight = maxHeight
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            item(key = "plex_detail_header", contentType = "plex_detail_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                        if (!hideHeaderSummary) VodPosterArtwork(
                        title = item.title,
                        posterUrl = plexItemArtworkUrl(plex, item),
                        imageLoader = imageLoader,
                        retryGeneration = retryGeneration,
                        decodeWidthPx = 280,
                        decodeHeightPx = 420,
                        cacheKey = detailArtworkKey,
                        isJellyfinArtwork = false,
                        modifier = Modifier
                            .fillMaxWidth(0.28f)
                            .aspectRatio(2f / 3f)
                            .clip(DialbirdShapeCard),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val metaLine = listOfNotNull(
                            item.year?.toString(),
                            item.contentRating.takeIf { it.isNotBlank() },
                            (item.durationMs / 60_000L).takeIf { it > 0L }?.let { stringResource(Res.string.common_minutes_short, it.toInt()) },
                        ).joinToString(" · ")
                        if (metaLine.isNotBlank()) {
                            Text(text = metaLine, color = DialbirdTextMuted, fontSize = 13.sp)
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            plex.activeRouteTier?.let { tier ->
                                DialbirdMetadataTag(
                                    text = stringResource(plexRouteTierLabelRes(tier)),
                                    tint = if (tier == PlexRouteTier.LAN_SMB) DialbirdLiveGreen else DialbirdGold,
                                )
                            }
                            badges.forEach { badge ->
                                DialbirdMetadataTag(text = badge, tint = DialbirdAccentText)
                            }
                        }
                        if (hideHeaderSummary) {
                            Text(
                                text = stringResource(Res.string.vod_episode_spoiler_hidden),
                                color = DialbirdTextMuted,
                                fontSize = 13.sp,
                            )
                        } else if (item.summary.isNotBlank()) {
                            Text(
                                text = item.summary,
                                color = DialbirdTextMuted,
                                fontSize = 13.sp,

                            )
                        }
                    }
                }
            }

            if (plex.isLoadingDetail) {
                item(key = "plex_detail_loading", contentType = "plex_detail_loading") {
                    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = DialbirdAccentText)
                    }
                }
            }
            val detailError = plex.errorMessage?.takeIf { !plex.isLoadingDetail && it.isNotBlank() }
            if (detailError != null) {
                item(key = "plex_detail_error", contentType = "plex_detail_error") {
                    Text(
                        text = detailError,
                        color = DialbirdRose,
                        fontSize = 12.sp,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }

            // Play Mode & Primary Play / Resume / Start Over Actions
            if (playableTarget != null) {
                item(key = "plex_detail_actions", contentType = "plex_detail_actions") {
                    val incomplete = (playableTarget.primaryMedia?.parts?.size ?: 0) > 1 &&
                        PlexPartSpan.resolve(playableTarget, playableTarget.primaryPart, null) == null
                    if (incomplete) {
                        Text(stringResource(Res.string.plex_split_incomplete), color = DialbirdTextMuted, fontSize = 13.sp)
                    }
                    val resumeMs = playableTarget.detailResumeMs(threshold).takeUnless { incomplete }
                    val episode = playableTarget.episodeCaption(isRtl = isRtl)
                    if (episode != null) {
                        Text(
                            text = if (isShowOrSeason && playableTarget.grandparentTitle.isNotBlank()) {
                                episode.subtitle.ifBlank { playableTarget.title }
                            } else {
                                listOf(episode.title, episode.subtitle).filter { it.isNotBlank() }.joinToString(" · ")
                            },
                            fontSize = 14.sp,
                            color = DialbirdWhite,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DialbirdActionPill(
                                label = if (resumeMs != null) {
                                    stringResource(Res.string.recordings_resume_at, LocaleFormatters.formatDuration(resumeMs, isRtl))
                                } else stringResource(Res.string.common_play),
                                selected = true,
                                accentTint = DialbirdGold,
                                focusRequester = primaryActionFocus,
                                onClick = { play(playableTarget) },
                            )
                            if (resumeMs != null) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.player_start_over),
                                    onClick = { play(playableTarget, restart = true) },
                                )
                            }
                            DialbirdActionPill(
                                label = stringResource(Res.string.player_playback_options),
                                leadingIcon = { tint -> DialbirdChevronGlyph(expanded = showPlaybackOptions, tint = tint, size = 12.dp) },
                                onClick = { showPlaybackOptions = !showPlaybackOptions },
                            )
                        }
                        if (showPlaybackOptions) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = stringResource(Res.string.player_playback_options),
                                    color = DialbirdTextMuted,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                FlowRow(
                                    modifier = Modifier.selectableGroup(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(
                                        PlexPlaybackMode.AUTO,
                                        PlexPlaybackMode.FORCE_DIRECT_PLAY,
                                        PlexPlaybackMode.FORCE_DIRECT_STREAM,
                                        PlexPlaybackMode.CONTROLLED_TRANSCODE,
                                    ).forEach { mode ->
                                        DialbirdActionPill(
                                            label = stringResource(plexPlaybackModeLabelRes(mode)),
                                            selected = selectedMode == mode,
                                            selectable = true,
                                            role = Role.Tab,
                                            accentTint = DialbirdGold,
                                            onClick = { selectedMode = mode },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (playableTarget != null && versions.isNotEmpty()) {
                item(key = "plex_detail_versions", contentType = "plex_detail_versions") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(Res.string.plex_versions_title),
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val currentPartId = playableTarget.primaryMedia?.startPart?.id
                            versions.forEach { version ->
                                val numbered = stringResource(Res.string.plex_version_number, version.number)
                                DialbirdActionPill(
                                    label = listOfNotNull(
                                        version.details.takeIf { it.isNotBlank() },
                                        numbered.takeIf { version.needsNumber },
                                    ).joinToString(" · "),
                                    selectable = true,
                                    selected = currentPartId == version.partId,
                                    accentTint = DialbirdGold,
                                    onClick = {
                                        val accepted = viewModel.plexController.selectPlaybackPart(playableTarget, version.partId)
                                        versionRefused = !accepted
                                        if (accepted) chosenPartId = version.partId
                                    },
                                )
                            }
                        }
                        if (versionRefused) {
                            Text(
                                text = stringResource(Res.string.parental_access_required),
                                color = DialbirdTextMuted,
                                fontSize = 13.sp,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
            }

            // Audio & Subtitle Track Selectors
            if (audioStreams.isNotEmpty()) {
                item(key = "plex_detail_audio", contentType = "plex_detail_audio") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(Res.string.plex_audio_tracks_title),
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            audioStreams.forEachIndexed { idx, st ->
                                val fallbackLabel = stringResource(Res.string.player_audio_track_fallback, idx + 1)
                                DialbirdActionPill(
                                    label = formatPlexStreamLabel(st, fallbackLabel),
                                    selectable = true,
                                    selected = (selectedAudioId ?: audioStreams.firstOrNull { it.selected }?.id
                                        ?: audioStreams.firstOrNull()?.id) == st.id,
                                    accentTint = DialbirdGold,
                                    onClick = { selectedAudioId = st.id },
                                )
                            }
                        }
                    }
                }
            }

            if (playableTarget != null && viewModel.plexController.canFindSubtitles(playableTarget)) {
                item(key = "plex_find_subs", contentType = "plex_find_subs") {
                    PlexFindSubtitles(viewModel, playableTarget, playableTarget.primaryPart?.id, plex.sessionRevision) { media, id ->
                        // Stay on the version the subtitle was added to.
                        chosenPartId = targetPartId ?: chosenPartId
                        refreshed = media
                        refreshedAtWatchedState = originalWatchedState
                        selectedSubId = id
                    }
                }
            }
            if (subtitleStreams.isNotEmpty()) {
                item(key = "plex_detail_subs", contentType = "plex_detail_subs") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(Res.string.plex_subtitle_tracks_title),
                            color = DialbirdWhite,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(Res.string.plex_subtitles_use_saved),
                                selectable = true,
                                selected = selectedSubId == null && !automaticSubtitles,
                                accentTint = DialbirdGold,
                                onClick = { selectedSubId = null; automaticSubtitles = false },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.common_auto),
                                selectable = true,
                                selected = selectedSubId == null && automaticSubtitles,
                                accentTint = DialbirdGold,
                                onClick = { selectedSubId = null; automaticSubtitles = true },
                            )
                            DialbirdActionPill(
                                label = stringResource(Res.string.plex_subtitles_off),
                                selectable = true,
                                selected = selectedSubId == PLEX_SUBTITLES_OFF,
                                accentTint = DialbirdGold,
                                onClick = { selectedSubId = PLEX_SUBTITLES_OFF },
                            )
                            subtitleStreams.forEachIndexed { idx, st ->
                                val fallbackLabel = stringResource(Res.string.player_subtitle_track_fallback, idx + 1)
                                val track = formatPlexStreamLabel(st, fallbackLabel)
                                val forced = stringResource(Res.string.plex_track_forced)
                                DialbirdActionPill(
                                    label = listOfNotNull(
                                        track,
                                        forced.takeIf { st.forced && !track.contains(it, true) },
                                        "SDH".takeIf { st.hearingImpaired && !track.contains(it, true) },
                                    ).joinToString(" · "),
                                    selectable = true,
                                    selected = selectedSubId == st.id,
                                    accentTint = DialbirdGold,
                                    onClick = { selectedSubId = st.id },
                                )
                            }
                        }
                    }
                }
            }

            // B5: Mark as watched / unwatched button outside playableTarget block so shows/seasons work too.
            val canToggleWatched = onToggleWatched != null && !state.isMutationRestricted && !plex.homeSessionLocked
            if (canToggleWatched) {
                item(key = "plex_detail_watched_toggle", contentType = "plex_detail_watched") {
                    val currentItem = plex.detailItem?.takeIf { it.ratingKey == item.ratingKey } ?: item
                    val targetWatched = !currentItem.isWatched
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(
                                    if (targetWatched) Res.string.vod_mark_watched else Res.string.vod_mark_unwatched,
                                ),
                                selected = currentItem.isWatched,
                                accentTint = DialbirdLiveGreen,
                                enabled = !markWatchedBusy,
                                focusRequester = markWatchedFocus,
                                onClick = {
                                    markWatchedFailed = false
                                    val hasAutoDeleteRule = existingRule?.enabled == true && existingRule.autoDeleteWatchedAndSynced
                                    if (isShowOrSeason || (targetWatched && hasAutoDeleteRule)) {
                                        confirmMarkWatchedTarget = currentItem to targetWatched
                                    } else {
                                        restoreMarkWatchedFocus = true
                                        markWatchedBusy = true
                                        actionScope.launch {
                                            val ok = onToggleWatched.invoke(currentItem, targetWatched)
                                            markWatchedBusy = false
                                            markWatchedFailed = !ok
                                        }
                                    }
                                },
                            )
                            if (isShowOrSeason && currentItem.unwatchedCount > 0) {
                                DialbirdMetadataTag(
                                    text = stringResource(Res.string.plex_unwatched_count, currentItem.unwatchedCount),
                                    tint = DialbirdGold,
                                )
                            }
                        }
                        if (markWatchedFailed) {
                            Text(
                                text = stringResource(Res.string.vod_mark_watched_failed),
                                color = DialbirdRose,
                                fontSize = 12.sp,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
            }

            // Offline Download Actions & Smart Rule (M84: hide downloads for multi-part split Plex items)
            val downloadTarget = playableTarget?.takeIf {
                !state.isMutationRestricted &&
                    (it.primaryMedia?.parts?.size ?: 1) <= 1 &&
                    OfflineDownloadPolicy.allowsEnqueue(it.librarySectionTitle, it.contentRating, state)
            }
            val canManageRule = !state.isMutationRestricted && seriesKey.isNotBlank() &&
                OfflineDownloadPolicy.allowsEnqueue(item.librarySectionTitle, item.contentRating, state)
            if (downloadTarget != null || canManageRule) {
                item(key = "plex_detail_dl", contentType = "plex_detail_dl") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (downloadTarget != null) {
                                DialbirdActionPill(
                                    label = stringResource(Res.string.vod_download),
                                    leadingIcon = { tint -> DialbirdChevronGlyph(expanded = showDownloadQualities, tint = tint, size = 12.dp) },
                                    onClick = { showDownloadQualities = !showDownloadQualities },
                                )
                            }
                            if (canManageRule && plex.serverMachineId.isNotBlank()) {
                                val activeRule = existingRule?.takeIf { it.enabled }
                                val ruleActive = activeRule != null
                                DialbirdActionPill(
                                    label = if (activeRule != null) {
                                        stringResource(Res.string.plex_smart_rule_active, activeRule.keepNextUnwatchedCount)
                                    } else {
                                        stringResource(Res.string.plex_smart_rule_next_n)
                                    },
                                    selected = ruleActive,
                                    accentTint = DialbirdGold,
                                    onClick = {
                                        val nextRule = if (ruleActive) null else PlexDownloadRuleEntity(
                                            profileId = state.activeProfile.id,
                                            serverMachineId = plex.serverMachineId,
                                            seriesRatingKey = seriesKey,
                                            seriesTitle = seriesTitle,
                                            keepNextUnwatchedCount = 3,
                                            autoDeleteWatchedAndSynced = true,
                                            wifiOnly = true,
                                            downloadMode = PlexDownloadMode.ORIGINAL.name,
                                            enabled = true,
                                            updatedAtEpochMs = System.currentTimeMillis(),
                                        )
                                        onToggleSmartRule(nextRule, !ruleActive)
                                    },
                                )
                            }
                        }
                        if (downloadTarget != null && showDownloadQualities) {
                            val modes = remember(
                                downloadTarget.ratingKey,
                                downloadTarget.primaryPart?.id,
                                downloadTarget.primaryPart?.sizeBytes,
                                downloadTarget.primaryPart?.durationMs,
                                downloadTarget.durationMs,
                            ) {
                                PlexDownloadSizing.selectableModes(
                                    item = downloadTarget,
                                    part = downloadTarget.primaryPart,
                                    canDirectPlayOriginal = true,
                                )
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    modes.forEach { mode ->
                                        val baseLabel = stringResource(plexDownloadModeLabelRes(mode))
                                        val estBytes = PlexDownloadSizing.estimateDownloadBytes(
                                            item = downloadTarget,
                                            part = downloadTarget.primaryPart,
                                            mode = mode,
                                        )
                                        val pillLabel = if (estBytes > 0L) {
                                            stringResource(
                                                Res.string.plex_download_estimated_size,
                                                baseLabel,
                                                formatBytesHumanReadable(estBytes, activeLocale, isRtl),
                                            )
                                        } else {
                                            baseLabel
                                        }
                                        DialbirdActionPill(
                                            label = pillLabel,
                                            modifier = Modifier.followEditorFocus(dialogBodyWidth, dialogBodyHeight),
                                            onClick = {
                                                showDownloadQualities = false
                                                onDownload(downloadTarget, mode)
                                            },
                                        )
                                    }
                                }
                                if (modes.any { it != PlexDownloadMode.ORIGINAL }) {
                                    Text(
                                        text = stringResource(Res.string.plex_download_conversion_warning),
                                        color = DialbirdTextMuted,
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (inSeason) {
                item(key = "plex_back_to_seasons", contentType = "plex_detail_back") {
                    DialbirdActionPill(
                        label = stringResource(Res.string.common_back) + " · " + stringResource(Res.string.plex_seasons_heading),
                        onClick = {
                            pendingDrillIsEpisode = false
                            onLoadChildren(item.ratingKey)
                        },
                    )
                }
            }
            // Season / Episode Drill-Down
            if (isShowOrSeason && children.isNotEmpty()) {
                val seasonsOnly = visibleChildren.isNotEmpty() && visibleChildren.all { it.type.equals("season", ignoreCase = true) }
                item(key = "plex_detail_children_hdr", contentType = "plex_children_hdr") {
                    Text(
                        text = stringResource(
                            when {
                                visibleChildren.isEmpty() -> Res.string.vod_no_episodes_found
                                seasonsOnly -> Res.string.plex_seasons_heading
                                else -> Res.string.plex_episodes_heading
                            },
                        ),
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                itemsIndexed(visibleChildren, key = { _, child -> "plex_child_${child.ratingKey}" }, contentType = { _, _ -> "plex_child" }) { idx, child ->
                    DialbirdDoubleRingCard(
                        modifier = Modifier.fillMaxWidth().let { mod ->
                            when {
                                idx != 0 -> mod
                                playableTarget == null -> mod.focusRequester(primaryActionFocus).focusRequester(drillFocus)
                                else -> mod.focusRequester(drillFocus)
                            }
                        },
                        onClick = {
                            if (child.type.equals("season", ignoreCase = true)) {
                                pendingDrillIsEpisode = true
                                onLoadChildren(child.ratingKey)
                            } else {
                                play(child)
                            }
                        },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val isEp = child.type.equals("episode", ignoreCase = true)
                            val hideEpSpoiler = state.hideUnstartedEpisodeSpoilers &&
                                isEp &&
                                !child.isWatched &&
                                child.viewOffsetMs <= 0L
                            if (isEp) {
                                val epArtPath = if (hideEpSpoiler) "" else child.thumb.ifBlank { child.art }
                                val epArtUrl = remember(plex.activeBaseUrl, epArtPath) {
                                    if (plex.activeBaseUrl.isBlank() || epArtPath.isBlank()) ""
                                    else PlexClient.buildImageUrl(plex.activeBaseUrl, epArtPath, "", 256, 144)
                                }
                                val epArtKey = remember(plex.artworkScope, plex.artworkProfileId, plex.activeHomeUserUuid, plex.serverMachineId, plex.sessionRevision, child.ratingKey, epArtPath) {
                                    PlexOwnership.artwork(plex, child, epArtPath, "epstill:256x144")
                                }
                                val epProgress = if (child.durationMs > 0L && child.viewOffsetMs > 0L && !child.isWatched) {
                                    (child.viewOffsetMs.toFloat() / child.durationMs.toFloat()).coerceIn(0f, 1f)
                                } else 0f
                                Box(
                                    modifier = Modifier
                                        .width(96.dp)
                                        .aspectRatio(16f / 9f)
                                        .clip(DialbirdShapeCard),
                                ) {
                                    VodPosterArtwork(
                                        title = child.title,
                                        posterUrl = epArtUrl,
                                        imageLoader = imageLoader,
                                        retryGeneration = retryGeneration,
                                        decodeWidthPx = 256,
                                        decodeHeightPx = 144,
                                        cacheKey = epArtKey,
                                        isJellyfinArtwork = false,
                                        modifier = Modifier.matchParentSize(),
                                    )
                                    if (epProgress > 0.01f) {
                                        val trackColor = CinemaGlassDarkPalette.overlayScrimStrong
                                        val fillColor = CinemaGlassDarkPalette.accent
                                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .fillMaxWidth()
                                                    .height(3.dp)
                                                    .semantics { progressBarRangeInfo = ProgressBarRangeInfo(epProgress, 0f..1f) }
                                                    .drawBehind {
                                                        drawRect(trackColor)
                                                        drawRect(fillColor, size = Size(size.width * epProgress, size.height))
                                                    },
                                            )
                                        }
                                    }
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                val prefix = when {
                                    isEp && child.index != null -> "${child.index}. "
                                    else -> ""
                                }
                                Text(
                                    text = "$prefix${child.title}",
                                    color = DialbirdWhite,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (hideEpSpoiler) {
                                    Text(
                                        text = stringResource(Res.string.vod_episode_spoiler_hidden),
                                        color = DialbirdTextMuted,
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                } else if (isEp && child.summary.isNotBlank()) {
                                    Text(
                                        text = child.summary,
                                        color = DialbirdTextMuted,
                                        fontSize = 11.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (child.type.equals("season", ignoreCase = true) && child.unwatchedCount > 0) {
                                DialbirdMetadataTag(
                                    text = stringResource(Res.string.plex_unwatched_count, child.unwatchedCount),
                                    tint = DialbirdGold,
                                )
                            } else if (child.isWatched) {
                                DialbirdMetadataTag(stringResource(Res.string.vod_watched), DialbirdLiveGreen)
                            }
                            val durMin = (child.durationMs / 60_000L).takeIf { it > 0L }
                            if (durMin != null) {
                                Text(text = stringResource(Res.string.common_minutes_short, durMin.toInt()), color = DialbirdTextMuted, style = TabularTextStyle, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            }
        }
    }

    confirmMarkWatchedTarget?.let { (target, watched) ->
        val targetIsContainer = target.type.equals("show", ignoreCase = true) || target.type.equals("season", ignoreCase = true)
        val showRuleWarning = watched && existingRule?.enabled == true && existingRule.autoDeleteWatchedAndSynced
        val warningText = if (showRuleWarning) stringResource(Res.string.vod_mark_watched_smart_rule_warning) else null
        val baseBody = if (targetIsContainer) {
            stringResource(Res.string.vod_mark_all_confirm_body, target.title)
        } else {
            target.title
        }
        val bodyText = if (warningText != null) "$baseBody\n\n$warningText" else baseBody
        DialbirdConfirmDialog(
            title = stringResource(
                when {
                    targetIsContainer && watched -> Res.string.vod_mark_all_watched_title
                    targetIsContainer -> Res.string.vod_mark_all_unwatched_title
                    watched -> Res.string.vod_mark_watched
                    else -> Res.string.vod_mark_unwatched
                },
            ),
            body = bodyText,
            confirmLabel = stringResource(if (watched) Res.string.vod_mark_watched else Res.string.vod_mark_unwatched),
            cancelLabel = stringResource(Res.string.common_cancel),
            onConfirm = {
                if (markWatchedBusy) return@DialbirdConfirmDialog
                confirmMarkWatchedTarget = null
                restoreMarkWatchedFocus = true
                markWatchedBusy = true
                actionScope.launch {
                    val ok = onToggleWatched?.invoke(target, watched) == true
                    markWatchedBusy = false
                    markWatchedFailed = !ok
                }
            },
            onDismiss = { if (!markWatchedBusy) confirmMarkWatchedTarget = null },
        )
    }
}

private fun plexDownloadModeLabelRes(mode: PlexDownloadMode) = when (mode) {
    PlexDownloadMode.ORIGINAL -> Res.string.plex_download_original
    PlexDownloadMode.TRANSCODED_1080P_8M -> Res.string.plex_download_qsv_1080p
    PlexDownloadMode.TRANSCODED_720P_4M -> Res.string.plex_download_qsv_720p
    PlexDownloadMode.TRANSCODED_480P_2M -> Res.string.plex_download_480p
}

@Composable
private fun formatBytesHumanReadable(bytes: Long, locale: Locale, isRtl: Boolean): String {
    val numberLocale = LocaleFormatters.westernDigitLocale(locale)
    val mb = bytes / (1024.0 * 1024.0)
    val formatted = if (mb >= 1024.0) {
        stringResource(Res.string.settings_unit_gb_fmt, String.format(numberLocale, "%.1f", mb / 1024.0))
    } else {
        stringResource(Res.string.settings_unit_mb_fmt, String.format(numberLocale, "%.0f", mb.coerceAtLeast(1.0)))
    }
    return LocaleFormatters.isolateLtr(formatted, isRtl)
}

private fun formatPlexStreamLabel(stream: PlexMediaStream, fallbackTrackLabel: String): String {
    val primary = stream.extendedDisplayTitle.ifBlank { stream.displayTitle }
    if (primary.isNotBlank()) return primary
    val lang = stream.language.ifBlank { stream.languageCode.uppercase(Locale.ROOT) }.ifBlank { fallbackTrackLabel }
    val codec = stream.codec.uppercase(Locale.ROOT)
    return listOfNotNull(lang, codec.takeIf { it.isNotBlank() }).joinToString(" · ")
}

/**
 * P01: Explicit confirmation dialog when the viewer's pinned Plex edition/version is offline and
 * only a different (or legacy untagged) downloaded copy exists locally.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlexOfflineAlternateDialog(
    prompt: PlexOfflineAlternatePrompt,
    onConfirmPlayDownloaded: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val confirmFocus = remember { FocusRequester() }
    val bodyHeadline = if (prompt.requestedVersionLabel.isNotBlank()) {
        stringResource(Res.string.plex_offline_alternate_body_named, prompt.requestedVersionLabel)
    } else {
        stringResource(Res.string.plex_offline_alternate_body)
    }
    AdaptiveDialogScaffold(
        title = stringResource(Res.string.plex_offline_alternate_title),
        onDismissRequest = onDismiss,
        maxWidth = 540.dp,
        initialFocusRequester = confirmFocus,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = bodyHeadline,
                color = DialbirdWhite,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DialbirdShapeCard)
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val titleWithVersion = listOf(prompt.title, prompt.downloadedVersionLabel)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                if (titleWithVersion.isNotBlank()) {
                    Text(
                        text = titleWithVersion,
                        color = DialbirdAccentText,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (prompt.downloadedDurationMs > 0L) {
                    Text(
                        text = stringResource(
                            Res.string.plex_offline_alternate_duration,
                            LocaleFormatters.formatDuration(prompt.downloadedDurationMs, isRtl),
                        ),
                        color = DialbirdTextMuted,
                        style = TabularTextStyle,
                        fontSize = 13.sp,
                    )
                }
                if (prompt.downloadedLanguages.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            Res.string.plex_offline_alternate_languages,
                            prompt.downloadedLanguages.joinToString(", "),
                        ),
                        color = DialbirdTextMuted,
                        fontSize = 13.sp,
                    )
                }
                if (prompt.downloadedResumePositionMs > 0L) {
                    Text(
                        text = stringResource(
                            Res.string.plex_offline_alternate_resume,
                            LocaleFormatters.formatDuration(prompt.downloadedResumePositionMs, isRtl),
                        ),
                        color = DialbirdLiveGreen,
                        style = TabularTextStyle,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            if (prompt.isLegacyAmbiguousCopy) {
                Text(
                    text = stringResource(Res.string.plex_offline_alternate_legacy_warning),
                    color = DialbirdGold,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_cancel),
                    onClick = onDismiss,
                )
                DialbirdActionPill(
                    label = stringResource(Res.string.plex_offline_alternate_confirm),
                    selected = true,
                    accentTint = DialbirdGold,
                    focusRequester = confirmFocus,
                    onClick = onConfirmPlayDownloaded,
                )
            }
        }
    }
}
