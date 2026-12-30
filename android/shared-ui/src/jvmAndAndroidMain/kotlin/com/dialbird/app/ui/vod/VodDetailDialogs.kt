package com.dialbird.app.ui.vod

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clip
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.vm.UxPersonalizationAndDiagnosticsController
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.DialbirdConfirmDialog
import com.dialbird.app.ui.RestoreFocusOnOverlayDismiss
import com.dialbird.app.ui.requestFocusSafely
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

internal fun findCachedTmdbMetadata(
    cache: Map<String, VodMetadataCacheEntity>,
    kind: VodKind,
    title: String,
    year: String = "",
): VodMetadataCacheEntity? {
    val exact = VodMetadataEnricher.buildCacheKey(kind, title, year)
    return cache[exact]
}

// A long overview can leave the entire season row uncomposed. Reveal its parent
// before scrolling the nested LazyRow, which waits for its own first layout.
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RevealSeriesAction(
    details: LazyListState,
    seasons: LazyListState,
    actionRow: Int,
    seasonIndex: Int?,
    requester: FocusRequester,
) {
    val useFocus = LocalIsTvDevice.current || LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedEffect(requester, actionRow, seasonIndex, useFocus) {
        if (useFocus && details.layoutInfo.visibleItemsInfo.none { it.index == actionRow }) {
            details.scrollToItem(actionRow)
        }
        if (seasonIndex != null) seasons.scrollToItem(seasonIndex)
        if (useFocus) {
            repeat(4) {
                withFrameNanos { }
                if (runCatching { requester.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
            }
        }
    }
}

internal fun canResumeDetail(positionMs: Long, durationMs: Long, thresholdPercent: Int): Boolean =
    positionMs >= 5_000L && !UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(
        positionMs, durationMs, thresholdPercent,
    )

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun JellyfinDetailDialog(
    item: JellyfinItem,
    serverUrl: String,
    cacheAccountKey: String,
    imageLoader: ImageLoader?,
    retryGeneration: Int = 0,
    seasons: List<JellyfinItem>,
    selectedSeasonId: String?,
    episodes: List<JellyfinItem>,
    isLoading: Boolean,
    tmdbMeta: VodMetadataCacheEntity? = null,
    downloads: List<VodDownloadEntity> = emptyList(),
    canDownloadItem: (JellyfinItem) -> Boolean = { true },
    isInWatchlist: Boolean = false,
    hideUnstartedEpisodeSpoilers: Boolean = false,
    watchedThresholdPercent: Int = 90,
    canToggleWatched: Boolean = false,
    onToggleWatched: (suspend (JellyfinItem, Boolean) -> Boolean)? = null,
    onToggleWatchlist: () -> Unit = {},
    onSelectSeason: (String) -> Unit,
    onPlayItem: (JellyfinItem, JellyfinItem?, List<JellyfinItem>, Boolean) -> Unit,
    onDownloadItem: (JellyfinItem) -> Unit = {},
    onFilterPerson: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val isSeries = item.type.equals("Series", ignoreCase = true)
    val distinctSeasons = remember(seasons) { seasons.distinctBy { it.id } }
    val distinctEpisodes = remember(episodes) { episodes.distinctBy { it.id } }
    var confirmMarkWatched by remember(item.id) { mutableStateOf<Pair<JellyfinItem, Boolean>?>(null) }
    var markWatchedBusy by remember(item.id) { mutableStateOf(false) }
    var markWatchedFailed by remember(item.id) { mutableStateOf(false) }
    var restoreMarkWatchedFocus by remember(item.id) { mutableStateOf(false) }
    val actionScope = rememberCoroutineScope()
    val isTv = LocalIsTvDevice.current
    val activeLocale = rememberActiveDialbirdLocale()
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val primaryActionFocus = remember(item.id) { FocusRequester() }
    val markWatchedFocus = remember(item.id) { FocusRequester() }
    val detailListState = rememberLazyListState()
    val seasonRowState = rememberLazyListState()
    RestoreFocusOnOverlayDismiss(
        overlayOpen = confirmMarkWatched != null,
        restoreTarget = markWatchedFocus,
        fallbackTarget = primaryActionFocus,
        enabled = isTv && !markWatchedBusy,
    )
    LaunchedEffect(markWatchedBusy, isTv) {
        if (!markWatchedBusy && restoreMarkWatchedFocus) {
            restoreMarkWatchedFocus = false
            if (isTv) {
                withFrameNanos { }
                if (!markWatchedFocus.requestFocusSafely()) {
                    primaryActionFocus.requestFocusSafely()
                }
            }
        }
    }
    val effectiveSeasonId = remember(distinctSeasons, selectedSeasonId) {
        selectedSeasonId?.takeIf { id -> distinctSeasons.any { it.id == id } } ?: distinctSeasons.firstOrNull()?.id
    }
    val effectiveSeasonIdx = remember(distinctSeasons, effectiveSeasonId) {
        distinctSeasons.indexOfFirst { it.id == effectiveSeasonId }.coerceAtLeast(0)
    }
    val hasPrimaryTarget = !isSeries || distinctSeasons.isNotEmpty() || (!isLoading && distinctEpisodes.isNotEmpty())
    val showMarkWatched = canToggleWatched && onToggleWatched != null
    val hero = remember(item, hideUnstartedEpisodeSpoilers) {
        item.artworkTarget(wide = false, hideSpoilers = hideUnstartedEpisodeSpoilers)
    }.takeIf { imageLoader != null }
    val heroPosterUrl = remember(serverUrl, hero) { hero?.url(serverUrl, 280).orEmpty() }
    val heroRawOriginalUrl = remember(serverUrl, hero) { hero?.url(serverUrl, 280, rawOriginal = true).orEmpty() }
    val heroForceJpgUrl = remember(serverUrl, hero) { hero?.url(serverUrl, 280, forceJpg = true).orEmpty() }
    val heroCacheKey = remember(cacheAccountKey, hero) { hero?.cacheKey(cacheAccountKey, 280) }

    val downloadsByItem = remember(downloads) {
        downloads.asReversed().filter { it.sourceId == "jellyfin" }.associateBy { it.itemId }
    }
    val movieFooter: (@Composable () -> Unit)? = if (!isSeries) {
        {
            VodMovieActionFooter(
                hasResume = canResumeDetail(item.resumePositionMs, item.durationMs, watchedThresholdPercent),
                existingDownload = downloadsByItem[item.id],
                canDownload = canDownloadItem(item),
                isInWatchlist = isInWatchlist,
                primaryActionFocus = primaryActionFocus,
                onPlay = { startOver -> onPlayItem(item, null, emptyList(), startOver) },
                onDownload = { onDownloadItem(item) },
                onToggleWatchlist = onToggleWatchlist,
            )
        }
    } else {
        null
    }

    AdaptiveDialogScaffold(
        title = item.name,
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryTarget },
        autoFocusCloseOnTv = true,
        footer = movieFooter,
    ) {
        if (isSeries && hasPrimaryTarget) {
            RevealSeriesAction(
                details = detailListState,
                seasons = seasonRowState,
                actionRow = if (showMarkWatched) 2 else 1,
                seasonIndex = effectiveSeasonIdx.takeIf { distinctSeasons.isNotEmpty() },
                requester = primaryActionFocus,
            )
        }
        LazyColumn(
            state = detailListState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "hero_header") {
                val durationLabel = if (item.durationMs > 0L) {
                    stringResource(Res.string.common_minutes_short, (item.durationMs / 60_000L).toInt().coerceAtLeast(1))
                } else {
                    null
                }
                val tags = buildList {
                    item.productionYear?.let { add(it.toString() to DialbirdAccentText) }
                    item.officialRating.takeIf { it.isNotBlank() }?.let { add(it to DialbirdTextMuted) }
                    item.communityRating?.let {
                        add(LocaleFormatters.isolateLtr(String.format(numberLocale, "★ %.1f", it), isRtl) to DialbirdAccentText)
                    }
                    durationLabel?.let { add(it to DialbirdLiveGreen) }
                }
                val hideHeaderOverview = hideUnstartedEpisodeSpoilers &&
                    item.type.equals("Episode", ignoreCase = true) &&
                    !item.played &&
                    item.resumePositionMs <= 0L
                VodDetailHeroHeader(
                    title = item.name,
                    posterUrl = heroPosterUrl,
                    rawOriginalUrl = heroRawOriginalUrl,
                    forceJpgUrl = heroForceJpgUrl,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    cacheKey = heroCacheKey,
                    isJellyfinArtwork = true,
                    tags = tags,
                    genreText = item.genres.joinToString(" · "),
                    overview = if (hideHeaderOverview) stringResource(Res.string.vod_episode_spoiler_hidden) else item.overview,
                    isSeries = isSeries,
                    tmdbMeta = tmdbMeta,
                    isInWatchlist = isInWatchlist,
                    onToggleWatchlist = onToggleWatchlist,
                    onFilterPerson = onFilterPerson,
                )
            }
            if (showMarkWatched) {
                item(key = "jf_mark_watched") {
                    val targetWatched = !item.played
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DialbirdActionPill(
                                label = stringResource(
                                    if (targetWatched) Res.string.vod_mark_watched else Res.string.vod_mark_unwatched,
                                ),
                                selected = item.played,
                                accentTint = DialbirdLiveGreen,
                                enabled = !markWatchedBusy,
                                focusRequester = markWatchedFocus,
                                onClick = {
                                    markWatchedFailed = false
                                    if (isSeries) {
                                        confirmMarkWatched = item to targetWatched
                                    } else {
                                        restoreMarkWatchedFocus = true
                                        markWatchedBusy = true
                                        actionScope.launch {
                                            val ok = onToggleWatched(item, targetWatched)
                                            markWatchedBusy = false
                                            markWatchedFailed = !ok
                                        }
                                    }
                                },
                            )
                            if (isSeries && (item.unwatchedItemCount ?: 0) > 0) {
                                DialbirdMetadataTag(
                                    text = stringResource(Res.string.plex_unwatched_count, item.unwatchedItemCount ?: 0),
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
            if (isSeries) {
                if (distinctSeasons.isNotEmpty()) {
                    item(key = "seasons", contentType = "jf_seasons_row") {
                        LazyRow(modifier = Modifier.selectableGroup(), state = seasonRowState, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(distinctSeasons, key = { _, s -> s.id }, contentType = { _, _ -> "jf_season" }) { idx, season ->
                                val isPrimarySeason = season.id == effectiveSeasonId
                                val isFirstSeason = idx == 0
                                val isLastSeason = idx == distinctSeasons.lastIndex
                                val seasonLabel = if ((season.unwatchedItemCount ?: 0) > 0) {
                                    "${season.name} (${season.unwatchedItemCount})"
                                } else {
                                    season.name
                                }
                                DialbirdActionPill(
                                    label = seasonLabel,
                                    selected = isPrimarySeason,
                                    selectable = true,
                                    accentTint = DialbirdGold,
                                    focusRequester = if (isPrimarySeason) primaryActionFocus else null,
                                    modifier = Modifier.focusProperties {
                                        start = if (isFirstSeason) FocusRequester.Cancel else FocusRequester.Default
                                        end = if (isLastSeason) FocusRequester.Cancel else FocusRequester.Default
                                    },
                                    onClick = { onSelectSeason(season.id) },
                                )
                            }
                        }
                    }
                }
                if (isLoading) {
                    item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = DialbirdAccentText)
                        }
                    }
                } else {
                    itemsIndexed(distinctEpisodes, key = { _, ep -> ep.id }, contentType = { _, _ -> "jf_episode" }) { idx, ep ->
                        val nextEp = distinctEpisodes.getOrNull(idx + 1)
                        val epCode = if (ep.seasonNumber != null && ep.episodeNumber != null) {
                            "${LocaleFormatters.isolateLtr("S${ep.seasonNumber}E${ep.episodeNumber}", isRtl)} · "
                        } else ""
                        val hasResume = canResumeDetail(ep.resumePositionMs, ep.durationMs, watchedThresholdPercent)
                        val epFrac = if (ep.durationMs > 0L && hasResume) {
                            (ep.resumePositionMs.toFloat() / ep.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val hideEpSpoiler = hideUnstartedEpisodeSpoilers && !ep.played && ep.resumePositionMs <= 0L
                        val epStillUrl = remember(serverUrl, ep.id, ep.episodeStillImageTag, hideEpSpoiler, imageLoader) {
                            if (hideEpSpoiler || imageLoader == null || ep.episodeStillImageTag.isBlank()) ""
                            else JellyfinClient.buildItemImageUrl(
                                serverUrl = serverUrl,
                                itemId = ep.id,
                                imageType = "Primary",
                                tag = ep.episodeStillImageTag,
                                maxWidth = 256,
                            )
                        }
                        VodEpisodeCard(
                            title = "$epCode${ep.name}",
                            durationMinutes = if (ep.durationMs > 0L) (ep.durationMs / 60_000L).toInt().coerceAtLeast(1) else null,
                            overview = ep.overview,
                            watched = ep.played,
                            hasResume = hasResume,
                            progressFraction = epFrac,
                            existingDownload = downloadsByItem[ep.id],
                            canDownload = canDownloadItem(ep),
                            primaryPlayFocusRequester = if (distinctSeasons.isEmpty() && idx == 0) primaryActionFocus else null,
                            thumbnailContent = {
                                VodPosterArtwork(
                                    title = ep.name,
                                    posterUrl = epStillUrl,
                                    imageLoader = imageLoader,
                                    retryGeneration = retryGeneration,
                                    decodeWidthPx = 256,
                                    decodeHeightPx = 144,
                                    cacheKey = if (ep.episodeStillImageTag.isNotBlank() && !hideEpSpoiler) {
                                        "jf4:$cacheAccountKey:${ep.id}:Primary:${ep.episodeStillImageTag}:256"
                                    } else null,
                                    isJellyfinArtwork = true,
                                    modifier = Modifier
                                        .width(96.dp)
                                        .aspectRatio(16f / 9f)
                                        .clip(DialbirdShapeCard),
                                )
                            },
                            hideOverview = hideEpSpoiler,
                            onPlay = { startOver -> onPlayItem(ep, nextEp, distinctEpisodes, startOver) },
                            onDownload = { onDownloadItem(ep) },
                        )
                    }
                }
            }
        }
    }

    confirmMarkWatched?.let { (target, watched) ->
        DialbirdConfirmDialog(
            title = stringResource(
                if (watched) Res.string.vod_mark_all_watched_title else Res.string.vod_mark_all_unwatched_title,
            ),
            body = stringResource(Res.string.vod_mark_all_confirm_body, target.name),
            confirmLabel = stringResource(if (watched) Res.string.vod_mark_watched else Res.string.vod_mark_unwatched),
            cancelLabel = stringResource(Res.string.common_cancel),
            onConfirm = {
                if (markWatchedBusy) return@DialbirdConfirmDialog
                confirmMarkWatched = null
                restoreMarkWatchedFocus = true
                markWatchedBusy = true
                actionScope.launch {
                    val ok = onToggleWatched?.invoke(target, watched) == true
                    markWatchedBusy = false
                    markWatchedFailed = !ok
                }
            },
            onDismiss = { if (!markWatchedBusy) confirmMarkWatched = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun IptvVodDetailDialog(
    detail: VodDetailInfo,
    imageLoader: ImageLoader,
    retryGeneration: Int = 0,
    isLoading: Boolean,
    progressByKey: Map<String, PlaybackProgressEntity>,
    watchedThresholdPercent: Int = 90,
    hideUnstartedEpisodeSpoilers: Boolean = false,
    tmdbMeta: VodMetadataCacheEntity? = null,
    downloads: List<VodDownloadEntity> = emptyList(),
    canDownload: Boolean = true,
    isInWatchlist: Boolean = false,
    onToggleWatchlist: () -> Unit = {},
    onPlayMovie: (startOver: Boolean) -> Unit,
    onPlayEpisode: (VodEpisodeItem, VodEpisodeItem?, List<VodEpisodeItem>, Boolean) -> Unit,
    onDownloadMovie: () -> Unit = {},
    onDownloadEpisode: (VodEpisodeItem) -> Unit = {},
    onFilterPerson: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val item = detail.item
    val isMovie = item.kind == VodKind.MOVIE
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val sortedSeasons = remember(detail.seasons) { detail.seasons.keys.sorted() }
    // Chosen once per loaded season list, so a progress update never overrides a manual selection.
    var selectedSeason by remember(item.id, sortedSeasons) {
        val lastWatchedSeason = detail.seasons.entries
            .mapNotNull { (season, episodes) ->
                episodes.mapNotNull { findIptvVodProgress(progressByKey, it.id)?.updatedAtEpochMs }.maxOrNull()?.let { season to it }
            }
            .maxByOrNull { it.second }
            ?.first
        mutableStateOf(lastWatchedSeason ?: sortedSeasons.firstOrNull() ?: 1)
    }
    val allFlat = remember(detail.seasons) { detail.seasons.entries.sortedBy { it.key }.flatMap { it.value }.distinctBy { it.id } }
    val nextByEpisodeId = remember(allFlat) {
        buildMap(allFlat.size) {
            for (i in 0 until allFlat.size - 1) {
                put(allFlat[i].id, allFlat[i + 1])
            }
        }
    }
    val primaryActionFocus = remember(item.id) { FocusRequester() }
    val detailListState = rememberLazyListState()
    val seasonRowState = rememberLazyListState()
    val hasPrimaryTarget = isMovie || sortedSeasons.isNotEmpty()
    val effectiveSeason = if (selectedSeason in sortedSeasons) selectedSeason else (sortedSeasons.firstOrNull() ?: selectedSeason)
    val effectiveSeasonIdx = remember(sortedSeasons, effectiveSeason) {
        sortedSeasons.indexOf(effectiveSeason).coerceAtLeast(0)
    }

    val downloadsByItem = remember(downloads, item.sourceId) {
        downloads.asReversed().filter { it.sourceId == item.sourceId }.associateBy { it.itemId }
    }
    val movieFooter: (@Composable () -> Unit)? = if (isMovie) {
        {
            val prog = findIptvVodProgress(progressByKey, item.id)
            VodMovieActionFooter(
                hasResume = prog != null && canResumeDetail(prog.positionMs, prog.durationMs, watchedThresholdPercent),
                existingDownload = downloadsByItem[item.savedItemId],
                canDownload = canDownload,
                isInWatchlist = isInWatchlist,
                primaryActionFocus = primaryActionFocus,
                onPlay = onPlayMovie,
                onDownload = onDownloadMovie,
                onToggleWatchlist = onToggleWatchlist,
            )
        }
    } else {
        null
    }

    AdaptiveDialogScaffold(
        title = item.title,
        onDismissRequest = onDismiss,
        maxWidth = 640.dp,
        initialFocusRequester = primaryActionFocus.takeIf { hasPrimaryTarget },
        autoFocusCloseOnTv = true,
        footer = movieFooter,
    ) {
        if (!isMovie && sortedSeasons.isNotEmpty()) {
            RevealSeriesAction(
                details = detailListState,
                seasons = seasonRowState,
                actionRow = 1,
                seasonIndex = effectiveSeasonIdx,
                requester = primaryActionFocus,
            )
        }
        LazyColumn(
            state = detailListState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 520.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "hero_header") {
                val durationLabel = if (detail.durationSec > 0) {
                    stringResource(Res.string.common_minutes_short, (detail.durationSec / 60).coerceAtLeast(1))
                } else {
                    null
                }
                val tags = buildList {
                    item.year.takeIf { it.isNotBlank() }?.let { add(it to DialbirdAccentText) }
                    item.rating.takeIf { it.isNotBlank() }?.let { add("★ $it" to DialbirdAccentText) }
                    durationLabel?.let { add(it to DialbirdLiveGreen) }
                }
                val fallbackDirectors = remember(detail.director) {
                    detail.director.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(4)
                }
                val fallbackCast = remember(detail.cast) {
                    detail.cast.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(8)
                }
                VodDetailHeroHeader(
                    title = item.title,
                    posterUrl = item.posterUrl,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    cacheKey = null,
                    isJellyfinArtwork = false,
                    tags = tags,
                    genreText = detail.genre,
                    overview = detail.plot,
                    isSeries = !isMovie,
                    tmdbMeta = tmdbMeta,
                    isInWatchlist = isInWatchlist,
                    onToggleWatchlist = onToggleWatchlist,
                    onFilterPerson = onFilterPerson,
                    fallbackPeopleContent = if (fallbackDirectors.isNotEmpty() || fallbackCast.isNotEmpty()) {
                        {
                            // Only indexed metadata can drive the library's person filter.
                            if (fallbackDirectors.isNotEmpty()) {
                                Text(stringResource(Res.string.vod_director_label), color = DialbirdTextMuted, fontSize = 11.sp)
                                Text(fallbackDirectors.joinToString(", "), color = DialbirdWhite)
                            }
                            if (fallbackCast.isNotEmpty()) {
                                Text(stringResource(Res.string.vod_cast_label), color = DialbirdTextMuted, fontSize = 11.sp)
                                Text(fallbackCast.joinToString(", "), color = DialbirdWhite)
                            }
                        }
                    } else {
                        null
                    },
                )
            }

            if (!isMovie) {
                if (isLoading && sortedSeasons.isEmpty()) {
                    item(key = "loading") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = DialbirdAccentText)
                        }
                    }
                } else if (sortedSeasons.isNotEmpty()) {
                    item(key = "seasons") {
                        LazyRow(modifier = Modifier.selectableGroup(), state = seasonRowState, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(sortedSeasons, key = { _, seasonNum -> "season_$seasonNum" }, contentType = { _, _ -> "vod_season" }) { idx, seasonNum ->
                                val isFirstSeason = idx == 0
                                val isLastSeason = idx == sortedSeasons.lastIndex
                                DialbirdActionPill(
                                    label = stringResource(Res.string.vod_season_label, seasonNum),
                                    selected = effectiveSeason == seasonNum,
                                    selectable = true,
                                    accentTint = DialbirdGold,
                                    focusRequester = if (effectiveSeason == seasonNum) primaryActionFocus else null,
                                    modifier = Modifier.focusProperties {
                                        start = if (isFirstSeason) FocusRequester.Cancel else FocusRequester.Default
                                        end = if (isLastSeason) FocusRequester.Cancel else FocusRequester.Default
                                    },
                                    onClick = { selectedSeason = seasonNum },
                                )
                            }
                        }
                    }
                    val episodes = detail.seasons[effectiveSeason].orEmpty().distinctBy { it.id }
                    items(episodes, key = { it.id }, contentType = { "vod_episode" }) { ep ->
                        val nextEp = nextByEpisodeId[ep.id]
                        val epProg = findIptvVodProgress(progressByKey, ep.id)
                        val watched = epProg != null && UxPersonalizationAndDiagnosticsController.hasReachedWatchedThreshold(
                            epProg.positionMs, epProg.durationMs, watchedThresholdPercent,
                        )
                        val hasResume = !watched && epProg != null && epProg.positionMs >= 5_000L
                        val epFrac = if (epProg != null && epProg.durationMs > 0L && hasResume) {
                            (epProg.positionMs.toFloat() / epProg.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        VodEpisodeCard(
                            title = "${LocaleFormatters.isolateLtr("S${ep.seasonNumber}E${ep.episodeNumber}", isRtl)} · ${ep.title}",
                            durationMinutes = if (ep.durationSec > 0) (ep.durationSec / 60).coerceAtLeast(1) else null,
                            overview = ep.overview,
                            hideOverview = hideUnstartedEpisodeSpoilers && (epProg?.positionMs ?: 0L) <= 0L,
                            watched = watched,
                            hasResume = hasResume,
                            progressFraction = epFrac,
                            existingDownload = downloadsByItem[ep.savedItemId],
                            canDownload = canDownload,
                            onPlay = { startOver -> onPlayEpisode(ep, nextEp, allFlat, startOver) },
                            onDownload = { onDownloadEpisode(ep) },
                        )
                    }
                } else {
                    item(key = "no_episodes") {
                        Text(stringResource(Res.string.vod_no_episodes_found), color = DialbirdTextMuted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VodTmdbMetadataSection(
    meta: VodMetadataCacheEntity,
    showOverview: Boolean,
    onSelectPerson: (String) -> Unit,
) {
    val directors = remember(meta.directorsJson) { VodMetadataEnricher.directorNames(meta) }
    val cast = remember(meta.castJson) { VodMetadataEnricher.castNames(meta) }
    val activeLocale = rememberActiveDialbirdLocale()
    val numberLocale = remember(activeLocale) { LocaleFormatters.westernDigitLocale(activeLocale) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (meta.ratingVoteAvg > 0.0) {
            DialbirdMetadataTag(
                text = stringResource(Res.string.vod_tmdb_rating_badge, String.format(numberLocale, "%.1f", meta.ratingVoteAvg)),
                tint = DialbirdGold,
            )
        }
        if (showOverview && meta.overview.isNotBlank()) {
            Text(
                text = meta.overview,
                color = DialbirdWhite,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
        }
        if (directors.isNotEmpty() || cast.isNotEmpty()) {
            VodPersonChipsGroup(
                directors = directors,
                cast = cast,
                onSelectPerson = onSelectPerson,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VodPersonChipsGroup(
    directors: List<String>,
    cast: List<String>,
    onSelectPerson: (String) -> Unit,
) {
    if (directors.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.vod_director_label), color = DialbirdTextMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                directors.forEach { person ->
                    DialbirdActionPill(
                        label = person,
                        accentTint = DialbirdGold,
                        onClick = { onSelectPerson(person) },
                    )
                }
            }
        }
    }
    if (cast.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(Res.string.vod_cast_label), color = DialbirdTextMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                cast.forEach { person ->
                    DialbirdActionPill(
                        label = person,
                        accentTint = DialbirdAccentText,
                        onClick = { onSelectPerson(person) },
                    )
                }
            }
        }
    }
}
