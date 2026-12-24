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
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clip
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdShapeCard
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.ui.AdaptiveDialogScaffold
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.vod.VodDetailInfo
import com.dialbird.app.vod.VodEpisodeItem
import com.dialbird.app.vod.VodKind
import com.dialbird.app.vod.VodMetadataEnricher
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import java.util.Locale

internal fun findCachedTmdbMetadata(
    cache: Map<String, VodMetadataCacheEntity>,
    kind: VodKind,
    title: String,
    year: String = "",
): VodMetadataCacheEntity? {
    val exact = VodMetadataEnricher.buildCacheKey(kind, title, year)
    return cache[exact] ?: cache[VodMetadataEnricher.buildCacheKey(kind, title, "")]
}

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
    val actionScope = rememberCoroutineScope()
    val primaryActionFocus = remember { FocusRequester() }
    val seasonRowState = rememberLazyListState()
    val effectiveSeasonId = remember(distinctSeasons, selectedSeasonId) {
        selectedSeasonId?.takeIf { id -> distinctSeasons.any { it.id == id } } ?: distinctSeasons.firstOrNull()?.id
    }
    val effectiveSeasonIdx = remember(distinctSeasons, effectiveSeasonId) {
        distinctSeasons.indexOfFirst { it.id == effectiveSeasonId }.coerceAtLeast(0)
    }
    val hasPrimaryTarget = !isSeries || distinctSeasons.isNotEmpty() || (!isLoading && distinctEpisodes.isNotEmpty())
    val isTvDialog = LocalIsTvDevice.current
    val isKeyboardDialog = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedEffect(isSeries, effectiveSeasonIdx, distinctSeasons.size, isTvDialog, isKeyboardDialog) {
        if (isSeries && distinctSeasons.isNotEmpty()) {
            seasonRowState.scrollToItem(effectiveSeasonIdx)
            if (isTvDialog || isKeyboardDialog) {
                withFrameNanos { }
                runCatching { primaryActionFocus.requestFocus() }
            }
        }
    }
    val targetId = item.primaryImageItemId.ifBlank {
        if (item.type.equals("Episode", true) && item.primaryImageTag.isBlank() && item.seriesId.isNotBlank()) item.seriesId else item.id
    }
    val imageType = item.primaryImageType.ifBlank { "Primary" }
    val heroPosterUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, imageLoader) {
        if (imageLoader == null) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = false,
        )
    }
    val heroRawOriginalUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, imageLoader) {
        if (imageLoader == null) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = false,
            rawOriginal = true,
        )
    }
    val heroForceJpgUrl = remember(serverUrl, targetId, imageType, item.primaryImageTag, imageLoader) {
        if (imageLoader == null) "" else JellyfinClient.buildItemImageUrl(
            serverUrl = serverUrl,
            itemId = targetId,
            imageType = imageType,
            tag = item.primaryImageTag,
            maxWidth = 280,
            allowTagless = true,
            forceJpg = true,
            rawOriginal = false,
        )
    }
    val heroCacheKey = remember(cacheAccountKey, targetId, imageType, item.primaryImageTag) {
        if (item.primaryImageTag.isNotBlank()) {
            "jf4:$cacheAccountKey:$targetId:$imageType:${item.primaryImageTag}:280"
        } else {
            "jf4:$cacheAccountKey:$targetId:$imageType:280"
        }
    }

    val downloadsByItem = remember(downloads) {
        downloads.asReversed().filter { it.sourceId == "jellyfin" }.associateBy { it.itemId }
    }
    val movieFooter: (@Composable () -> Unit)? = if (!isSeries) {
        {
            VodMovieActionFooter(
                hasResume = item.resumePositionMs >= 5_000L,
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
        LazyColumn(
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
                    item.communityRating?.let { add(String.format(Locale.US, "★ %.1f", it) to DialbirdAccentText) }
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
            if (canToggleWatched && onToggleWatched != null) {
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
                                onClick = {
                                    markWatchedFailed = false
                                    if (isSeries) {
                                        confirmMarkWatched = item to targetWatched
                                    } else {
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
                            "S${ep.seasonNumber}E${ep.episodeNumber} · "
                        } else ""
                        val hasResume = ep.resumePositionMs >= 5_000L
                        val epFrac = if (ep.durationMs > 0L && hasResume) {
                            (ep.resumePositionMs.toFloat() / ep.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        val hideEpSpoiler = hideUnstartedEpisodeSpoilers && !ep.played && ep.resumePositionMs <= 0L
                        val epStillUrl = remember(serverUrl, ep.id, ep.episodeStillImageTag, hideEpSpoiler) {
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
        AlertDialog(
            onDismissRequest = { if (!markWatchedBusy) confirmMarkWatched = null },
            title = {
                Text(
                    stringResource(
                        if (watched) Res.string.vod_mark_all_watched_title else Res.string.vod_mark_all_unwatched_title,
                    ),
                )
            },
            text = { Text(stringResource(Res.string.vod_mark_all_confirm_body, target.name)) },
            confirmButton = {
                DialbirdActionPill(
                    label = stringResource(if (watched) Res.string.vod_mark_watched else Res.string.vod_mark_unwatched),
                    selected = true,
                    accentTint = DialbirdLiveGreen,
                    enabled = !markWatchedBusy,
                    onClick = {
                        confirmMarkWatched = null
                        markWatchedBusy = true
                        actionScope.launch {
                            val ok = onToggleWatched?.invoke(target, watched) == true
                            markWatchedBusy = false
                            markWatchedFailed = !ok
                        }
                    },
                )
            },
            dismissButton = {
                DialbirdActionPill(
                    label = stringResource(Res.string.common_cancel),
                    enabled = !markWatchedBusy,
                    onClick = { confirmMarkWatched = null },
                )
            },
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
    tmdbMeta: VodMetadataCacheEntity? = null,
    downloads: List<VodDownloadEntity> = emptyList(),
    canDownload: Boolean = true,
    isInWatchlist: Boolean = false,
    hideUnstartedEpisodeSpoilers: Boolean = false,
    canToggleWatched: Boolean = false,
    onToggleWatched: (suspend (JellyfinItem, Boolean) -> Boolean)? = null,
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
    val primaryActionFocus = remember { FocusRequester() }
    val seasonRowState = rememberLazyListState()
    val hasPrimaryTarget = isMovie || sortedSeasons.isNotEmpty()
    val effectiveSeason = if (selectedSeason in sortedSeasons) selectedSeason else (sortedSeasons.firstOrNull() ?: selectedSeason)
    val effectiveSeasonIdx = remember(sortedSeasons, effectiveSeason) {
        sortedSeasons.indexOf(effectiveSeason).coerceAtLeast(0)
    }
    val isTvDialog = LocalIsTvDevice.current
    val isKeyboardDialog = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedEffect(!isMovie, effectiveSeasonIdx, sortedSeasons.size, isTvDialog, isKeyboardDialog) {
        if (!isMovie && sortedSeasons.isNotEmpty()) {
            seasonRowState.scrollToItem(effectiveSeasonIdx)
            if (isTvDialog || isKeyboardDialog) {
                withFrameNanos { }
                runCatching { primaryActionFocus.requestFocus() }
            }
        }
    }

    val downloadsByItem = remember(downloads, item.sourceId) {
        downloads.asReversed().filter { it.sourceId == item.sourceId }.associateBy { it.itemId }
    }
    val movieFooter: (@Composable () -> Unit)? = if (isMovie) {
        {
            val prog = findIptvVodProgress(progressByKey, item.id)
            VodMovieActionFooter(
                hasResume = prog != null && prog.positionMs >= 5_000L,
                existingDownload = downloadsByItem[item.id],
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
        LazyColumn(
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
                                Text(fallbackDirectors.joinToString(", "))
                            }
                            if (fallbackCast.isNotEmpty()) {
                                Text(stringResource(Res.string.vod_cast_label), color = DialbirdTextMuted, fontSize = 11.sp)
                                Text(fallbackCast.joinToString(", "))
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
                        val hasResume = epProg != null && epProg.positionMs >= 5_000L
                        val epFrac = if (epProg != null && epProg.durationMs > 0L && hasResume) {
                            (epProg.positionMs.toFloat() / epProg.durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f
                        VodEpisodeCard(
                            title = "S${ep.seasonNumber}E${ep.episodeNumber} · ${ep.title}",
                            durationMinutes = if (ep.durationSec > 0) (ep.durationSec / 60).coerceAtLeast(1) else null,
                            overview = ep.overview,
                            watched = false,
                            hasResume = hasResume,
                            progressFraction = epFrac,
                            existingDownload = downloadsByItem[ep.id],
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (meta.ratingVoteAvg > 0.0) {
            DialbirdMetadataTag(
                text = stringResource(Res.string.vod_tmdb_rating_badge, String.format(Locale.US, "%.1f", meta.ratingVoteAvg)),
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
