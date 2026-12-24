package com.dialbird.app.ui.vod

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.data.db.VodMetadataCacheEntity
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdBorderSubtle
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdCardSurface
import com.dialbird.app.ui.theme.DialbirdGold
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdShapeCard
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun VodDownloadActionPill(
    existingDownload: VodDownloadEntity?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DialbirdActionPill(
        label = if (existingDownload != null) {
            vodDownloadStatusLabel(existingDownload.status)
        } else {
            stringResource(Res.string.vod_download)
        },
        selected = existingDownload?.status == VodDownloadEntity.STATUS_COMPLETED,
        accentTint = DialbirdAccentText,
        modifier = modifier,
        onClick = {
            if (existingDownload == null || existingDownload.status == VodDownloadEntity.STATUS_FAILED ||
                existingDownload.status == VodDownloadEntity.STATUS_CANCELLED
            ) onClick()
        },
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun VodMovieActionFooter(
    hasResume: Boolean,
    existingDownload: VodDownloadEntity?,
    canDownload: Boolean,
    isInWatchlist: Boolean,
    primaryActionFocus: FocusRequester,
    onPlay: (startOver: Boolean) -> Unit,
    onDownload: () -> Unit,
    onToggleWatchlist: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DialbirdActionPill(
            label = stringResource(if (hasResume) Res.string.vod_resume else Res.string.common_play),
            selected = true,
            accentTint = DialbirdLiveGreen,
            focusRequester = primaryActionFocus,
            modifier = Modifier.focusProperties {
                start = FocusRequester.Cancel
            },
            onClick = { onPlay(false) },
        )
        if (hasResume) {
            DialbirdActionPill(
                label = stringResource(Res.string.vod_play_from_start),
                accentTint = DialbirdGold,
                onClick = { onPlay(true) },
            )
        }
        if (canDownload) {
            VodDownloadActionPill(
                existingDownload = existingDownload,
                onClick = onDownload,
            )
        }
        DialbirdActionPill(
            label = stringResource(if (isInWatchlist) Res.string.vod_watchlist_remove else Res.string.vod_watchlist_add),
            selected = isInWatchlist,
            accentTint = DialbirdGold,
            onClick = onToggleWatchlist,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VodDetailHeroHeader(
    title: String,
    posterUrl: String,
    imageLoader: ImageLoader?,
    retryGeneration: Int,
    cacheKey: String?,
    isJellyfinArtwork: Boolean,
    tags: List<Pair<String, Color>>,
    genreText: String,
    overview: String,
    isSeries: Boolean,
    tmdbMeta: VodMetadataCacheEntity?,
    isInWatchlist: Boolean,
    onToggleWatchlist: () -> Unit,
    onFilterPerson: (String) -> Unit,
    rawOriginalUrl: String = "",
    forceJpgUrl: String = "",
    fallbackPeopleContent: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        VodPosterArtwork(
            title = title,
            posterUrl = posterUrl,
            rawOriginalUrl = rawOriginalUrl,
            forceJpgUrl = forceJpgUrl,
            imageLoader = imageLoader,
            retryGeneration = retryGeneration,
            decodeWidthPx = 280,
            decodeHeightPx = 420,
            cacheKey = cacheKey,
            isJellyfinArtwork = isJellyfinArtwork,
            modifier = Modifier
                .width(84.dp)
                .height(126.dp)
                .clip(VodHeroPosterShape)
                .border(1.dp, DialbirdCardDivider, VodHeroPosterShape),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (tags.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    tags.forEach { (label, tint) ->
                        DialbirdMetadataTag(label, tint)
                    }
                }
            }
            if (genreText.isNotBlank()) {
                Text(genreText, color = DialbirdTextMuted, fontSize = 12.sp)
            }
            if (overview.isNotBlank()) {
                Text(
                    text = overview,
                    color = DialbirdWhite,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    maxLines = if (isSeries) 5 else Int.MAX_VALUE,
                    overflow = if (isSeries) TextOverflow.Ellipsis else TextOverflow.Clip,
                )
            }
            if (tmdbMeta != null) {
                VodTmdbMetadataSection(
                    meta = tmdbMeta,
                    showOverview = overview.isBlank(),
                    onSelectPerson = onFilterPerson,
                )
            } else {
                fallbackPeopleContent?.invoke()
            }
            if (isSeries) {
                DialbirdActionPill(
                    label = stringResource(if (isInWatchlist) Res.string.vod_watchlist_remove else Res.string.vod_watchlist_add),
                    selected = isInWatchlist,
                    accentTint = DialbirdGold,
                    onClick = onToggleWatchlist,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun VodEpisodeCard(
    title: String,
    durationMinutes: Int?,
    overview: String,
    watched: Boolean,
    hasResume: Boolean,
    progressFraction: Float,
    existingDownload: VodDownloadEntity?,
    canDownload: Boolean,
    primaryPlayFocusRequester: FocusRequester? = null,
    thumbnailContent: (@Composable () -> Unit)? = null,
    hideOverview: Boolean = false,
    onPlay: (startOver: Boolean) -> Unit,
    onDownload: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DialbirdShapeCard)
            .background(DialbirdCardSurface)
            .border(1.dp, DialbirdBorderSubtle, DialbirdShapeCard)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top,
        ) {
            if (thumbnailContent != null) {
                thumbnailContent()
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        color = DialbirdWhite,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (durationMinutes != null && durationMinutes > 0) {
                        Text(
                            text = stringResource(Res.string.common_minutes_short, durationMinutes),
                            color = DialbirdTextMuted,
                            style = TabularTextStyle,
                            fontSize = 11.sp,
                            maxLines = 1,
                        )
                    }
                    if (watched) {
                        DialbirdMetadataTag("✓ " + stringResource(Res.string.vod_watched), DialbirdLiveGreen)
                    } else if (hasResume) {
                        DialbirdMetadataTag(stringResource(Res.string.vod_resume), DialbirdAccentText)
                    }
                }
                if (hideOverview) {
                    Text(
                        text = stringResource(Res.string.vod_episode_spoiler_hidden),
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (overview.isNotBlank()) {
                    Text(
                        text = overview,
                        color = DialbirdTextMuted,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (progressFraction > 0.01f && !watched) {
            val barTrack = DialbirdCardDivider
            val barFill = DialbirdLiveGreen
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .drawBehind {
                            val r = size.height / 2f
                            drawRoundRect(barTrack, cornerRadius = CornerRadius(r, r))
                            drawRoundRect(
                                barFill,
                                size = Size(size.width * progressFraction.coerceIn(0f, 1f), size.height),
                                cornerRadius = CornerRadius(r, r),
                            )
                        },
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DialbirdActionPill(
                label = stringResource(if (hasResume) Res.string.vod_resume else Res.string.common_play),
                selected = true,
                accentTint = DialbirdLiveGreen,
                focusRequester = primaryPlayFocusRequester,
                modifier = Modifier.focusProperties {
                    start = FocusRequester.Cancel
                    if (!hasResume && !canDownload) {
                        end = FocusRequester.Cancel
                    }
                },
                onClick = { onPlay(false) },
            )
            if (hasResume) {
                DialbirdActionPill(
                    label = stringResource(Res.string.player_start_over),
                    accentTint = DialbirdGold,
                    modifier = if (!canDownload) {
                        Modifier.focusProperties { end = FocusRequester.Cancel }
                    } else {
                        Modifier
                    },
                    onClick = { onPlay(true) },
                )
            }
            if (canDownload) {
                VodDownloadActionPill(
                    existingDownload = existingDownload,
                    modifier = Modifier.focusProperties { end = FocusRequester.Cancel },
                    onClick = onDownload,
                )
            }
        }
    }
}
