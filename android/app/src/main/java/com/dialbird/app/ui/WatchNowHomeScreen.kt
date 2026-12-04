package com.dialbird.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import com.dialbird.app.MainUiState
import com.dialbird.app.MainViewModel
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.AndroidArtworkLoaders
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.rememberEpgNowBucketSec
import com.dialbird.app.ui.vod.JellyfinPosterCard

@Composable
internal fun WatchNowHomeScreen(
    state: MainUiState,
    viewModel: MainViewModel,
    entryFocus: FocusRequester,
) {
    val palette = LocalDialbirdColors.current
    val nowSec = rememberEpgNowBucketSec(state.epgSummaryEpochSec)
    val available = remember(state.visibleChannels, state.unhealthyChannelIds, state.showUnhealthyFeeds) {
        if (state.showUnhealthyFeeds || state.unhealthyChannelIds.isEmpty()) state.visibleChannels
        else state.visibleChannels.filterNot { it.channelId in state.unhealthyChannelIds }
    }
    val favorites = remember(available, state.favoriteChannelIds) {
        ChannelDirectoryPolicy.resolveFavoriteChannels(available, state.favoriteChannelIds).take(12)
    }
    val live = favorites.ifEmpty { available.take(12) }
    val canShowJellyfin = state.jellyfin.enabled && state.jellyfin.isConfigured &&
        !(state.parent.restricted && state.parent.lockReplays)
    val jellyfinItems = remember(canShowJellyfin, state.jellyfin.resumeItems, state.parent) {
        if (canShowJellyfin) {
            state.jellyfin.resumeItems.asSequence()
                .filter { it.resumePositionMs > 0 && ParentalGate.allowsVodCategory(it.libraryViewName, state.parent) }
                .take(10).toList()
        } else emptyList()
    }
    val resume = jellyfinItems.firstOrNull()
    val otherProgress = remember(state.continueWatching) {
        state.continueWatching.filter { !it.itemType.equals("live", ignoreCase = true) && it.positionMs > 0L }
            .take(10)
    }
    val localResume = if (resume == null) otherProgress.firstOrNull(viewModel::canPromoteHomeResume) else null
    val featuredChannel = if (resume == null && localResume == null) favorites.firstOrNull() else null
    val featuredProgram = featuredChannel?.let {
        EpgSelectionPolicy.selectCurrentAndNext(state.epgByChannelId[it.channelId].orEmpty(), nowSec).first
    }
    val hasHero = resume != null || localResume != null || featuredChannel != null
    val hasEnabledSource = state.sources.any { it.enabled }
    val context = LocalContext.current
    val session = state.jellyfin.sessionRevision
    val server = state.jellyfin.serverUrl
    val imageLoader = remember(context, server, canShowJellyfin, session) {
        if (canShowJellyfin) AndroidArtworkLoaders.jellyfinImageLoader(context, viewModel.jellyfinServerOrigin()) else null
    }
    LaunchedEffect(canShowJellyfin, session) {
        if (canShowJellyfin && state.jellyfin.views.isEmpty()) viewModel.loadJellyfinHome()
    }

    var lastFocusedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val requesters = rememberTvFocusRestoreScope()
    LaunchedEffect(state.pendingContentFocusRestore, state.returnToContentFocusSeq) {
        if (state.pendingContentFocusRestore) {
            withFrameNanos { }
            val restored = lastFocusedKey?.let {
                runCatching { requesters.rememberRequester(it).requestFocus() }.getOrDefault(false)
            }
            if (restored != true) runCatching { entryFocus.requestFocus() }
            viewModel.consumePendingContentFocusRestore()
        }
    }
    fun Modifier.homeFocus(key: String): Modifier =
        focusRequester(requesters.rememberRequester(key)).onFocusChanged {
            if (it.isFocused) lastFocusedKey = key
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (hasHero) {
            item(key = "home_featured") {
                CinemaHomeHero(
                    title = resume?.name ?: localResume?.title
                        ?: featuredProgram?.title?.ifBlank { featuredChannel?.title.orEmpty() }
                        ?: featuredChannel?.title.orEmpty(),
                    subtitle = if (resume != null || localResume != null) {
                        resume?.seriesName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.vod_continue_watching)
                    } else featuredChannel?.title.orEmpty(),
                    actionLabel = stringResource(if (featuredChannel == null) R.string.common_resume else R.string.guide_watch_live),
                    resume = resume,
                    channel = featuredChannel,
                    imageLoader = imageLoader,
                    serverUrl = server,
                    modifier = Modifier.focusRequester(entryFocus).homeFocus("hero"),
                    onClick = {
                        when {
                            resume != null -> viewModel.openJellyfinPlayback(resume)
                            localResume != null -> viewModel.openContinueWatchingItem(localResume)
                            featuredChannel != null -> viewModel.openChannelInSinglePlayer(featuredChannel)
                        }
                    },
                )
            }
        }
        item(key = "home_live_heading") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(if (favorites.isEmpty()) R.string.home_on_now else R.string.home_on_now_favorites),
                    Modifier.weight(1f).semantics { heading() },
                    color = palette.textPrimary,
                    style = MaterialTheme.typography.titleLarge,
                )
                DialbirdActionPill(
                    label = stringResource(if (hasEnabledSource || live.isNotEmpty()) R.string.nav_tv_guide else R.string.guide_add_source),
                    modifier = Modifier
                        .then(if (!hasHero) Modifier.focusRequester(entryFocus) else Modifier)
                        .homeFocus("guide"),
                    onClick = { viewModel.selectSection(if (hasEnabledSource || live.isNotEmpty()) NavSection.TV_GUIDE else NavSection.SETTINGS) },
                )
                if (live.isNotEmpty()) {
                    DialbirdActionPill(
                        label = stringResource(R.string.nav_all_channels),
                        modifier = Modifier.homeFocus("channels"),
                        onClick = { viewModel.selectSection(NavSection.ALL_CHANNELS) },
                    )
                }
            }
        }
        if (live.isNotEmpty()) {
            item(key = "home_live_shelf") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(live, key = { it.channelId }) { channel ->
                        val program = EpgSelectionPolicy.selectCurrentAndNext(
                            state.epgByChannelId[channel.channelId].orEmpty(), nowSec,
                        ).first
                        DialbirdDoubleRingCard(
                            modifier = Modifier.width(192.dp).homeFocus("live:${channel.channelId}"),
                            onClick = { viewModel.openChannelInSinglePlayer(channel) },
                        ) {
                            Column {
                                Box(
                                    Modifier.fillMaxWidth().aspectRatio(16f / 7).background(
                                        Brush.linearGradient(listOf(palette.cardFocused, palette.drawer)),
                                    ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    ChannelBadgeOrLogo(channel, size = 47.dp)
                                }
                                Column(
                                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        program?.title?.ifBlank { channel.title } ?: channel.title,
                                        color = palette.textPrimary,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        if (program != null) channel.title else stringResource(R.string.bucket_live_tv),
                                        color = palette.textMuted,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            item(key = "home_live_empty") {
                Text(
                    stringResource(when {
                        state.isSyncing -> R.string.guide_loading_channels_title
                        !hasEnabledSource -> R.string.common_no_sources_configured
                        else -> R.string.guide_no_group_channels_title
                    }),
                    Modifier.padding(horizontal = 4.dp),
                    color = palette.textMuted,
                )
            }
        }
        if (jellyfinItems.isNotEmpty() || otherProgress.isNotEmpty()) {
            item(key = "home_continue_watching") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.vod_continue_watching),
                        Modifier.padding(horizontal = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.textPrimary,
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(jellyfinItems, key = { "jellyfin:${it.id}" }) { item ->
                            JellyfinPosterCard(
                                item = item,
                                serverUrl = server,
                                cacheAccountKey = "${server.hashCode()}:${state.jellyfin.username.hashCode()}",
                                imageLoader = imageLoader,
                                retryGeneration = 0,
                                modifier = Modifier.width(116.dp).homeFocus("jellyfin:${item.id}"),
                                onClick = { viewModel.openJellyfinPlayback(item) },
                            )
                        }
                        items(otherProgress, key = { "progress:${it.itemKey}" }) { item ->
                            DialbirdDoubleRingCard(
                                modifier = Modifier.width(160.dp).homeFocus("progress:${item.itemKey}"),
                                onClick = { viewModel.openContinueWatchingItem(item) },
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().heightIn(min = 105.dp).padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
                                ) {
                                    Text(
                                        item.title,
                                        color = palette.textPrimary,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (item.durationMs > 0L) {
                                        val progress = (item.positionMs.toFloat() / item.durationMs).coerceIn(0f, 1f)
                                        Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(palette.cardDivider)) {
                                            Box(Modifier.fillMaxWidth(progress).height(3.dp).background(palette.accent))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CinemaHomeHero(
    title: String,
    subtitle: String,
    actionLabel: String,
    resume: JellyfinItem?,
    channel: ChannelEntity?,
    imageLoader: ImageLoader?,
    serverUrl: String,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalDialbirdColors.current
    val image = remember(resume, serverUrl, imageLoader) {
        if (resume == null || imageLoader == null || resume.backdropImageTag.isBlank()) "" else
            JellyfinClient.buildItemImageUrl(
                serverUrl = serverUrl,
                itemId = resume.id,
                imageType = "Backdrop",
                tag = resume.backdropImageTag,
                maxWidth = 720,
            )
    }
    DialbirdDoubleRingCard(modifier.fillMaxWidth(), onClick = onClick) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = 132.dp).clip(RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (image.isNotBlank() && imageLoader != null) {
                AsyncImage(
                    model = image,
                    contentDescription = null,
                    imageLoader = imageLoader,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
                Box(Modifier.matchParentSize().background(Color(0xC9081322)))
            } else {
                Box(Modifier.matchParentSize().background(Brush.linearGradient(listOf(palette.card, palette.cardFocused))))
            }
            val textColor = if (image.isBlank()) palette.textPrimary else Color(0xFFF2F6FB)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (subtitle.isNotBlank() && subtitle != title) {
                        Text(subtitle, color = textColor, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    }
                    Text(
                        title,
                        color = textColor,
                        style = MaterialTheme.typography.headlineMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        actionLabel,
                        Modifier.clip(CircleShape).background(palette.accent).padding(horizontal = 12.dp, vertical = 4.dp),
                        color = palette.onAccent,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (channel != null) ChannelBadgeOrLogo(channel, size = 65.dp)
            }
        }
    }
}
