package com.dialbird.app.ui.guide

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.sports.ChannelDirectoryPolicy
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.ui.DialbirdFavoriteStarGlyph
import com.dialbird.app.ui.theme.ChannelBadgeOrLogo
import com.dialbird.app.ui.theme.DialbirdAccentText
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdCardDivider
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdFavoritePill
import com.dialbird.app.ui.theme.DialbirdLiveGreen
import com.dialbird.app.ui.theme.DialbirdMetadataTag
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdTextSubtle
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.app.ui.theme.formatEpochClock
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import java.util.TimeZone

@Immutable
data class ChannelGuideRowLabels(
    val noScheduleInfo: String,
    val channelOptions: String,
    val nowPlayingBadge: String,
    val catchupBadge: String,
    val offlineBadge: String,
)

@Composable
fun rememberChannelGuideRowLabels(): ChannelGuideRowLabels {
    val noScheduleInfo = stringResource(Res.string.guide_no_schedule_info)
    val channelOptions = stringResource(Res.string.guide_channel_options)
    val nowPlayingBadge = stringResource(Res.string.guide_now_playing_badge)
    val catchupBadge = stringResource(Res.string.common_catchup)
    val offlineBadge = stringResource(Res.string.common_offline)
    return remember(noScheduleInfo, channelOptions, nowPlayingBadge, catchupBadge, offlineBadge) {
        ChannelGuideRowLabels(
            noScheduleInfo = noScheduleInfo,
            channelOptions = channelOptions,
            nowPlayingBadge = nowPlayingBadge,
            catchupBadge = catchupBadge,
            offlineBadge = offlineBadge,
        )
    }
}

@Composable
internal fun Modifier.guideChannelState(isFavorite: Boolean, isPreviewing: Boolean): Modifier {
    if (!isFavorite && !isPreviewing) return this
    val favorite = if (isFavorite) stringResource(Res.string.a11y_favorite_channel) else null
    val preview = if (isPreviewing) stringResource(Res.string.player_segment_preview) else null
    val status = listOfNotNull(favorite, preview).joinToString(" · ")
    return semantics { stateDescription = status }
}

@Composable
fun ChannelGuideRow(
    channel: ChannelEntity,
    modifier: Modifier = Modifier,
    showOptions: Boolean = false,
    programs: List<EpgProgramEntity>,
    nowSec: Long = Long.MIN_VALUE,
    nowSecState: State<Long>? = null,
    activeTimeZone: TimeZone = TimeZone.getDefault(),
    use24Hour: Boolean = false,
    isPhoneCompact: Boolean = false,
    isFavorite: Boolean = false,
    isUnhealthy: Boolean = false,
    isPreviewing: Boolean = false,
    isNowPlaying: Boolean = false,
    verifiedBadge: String? = null,
    labels: ChannelGuideRowLabels? = null,
    replayList: Boolean = false,
    cardFocusRequester: FocusRequester? = null,
    onFocused: () -> Unit = {},
    onPointerEnter: (() -> Unit)? = null,
    onPointerExit: (() -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val activeLocale = rememberActiveDialbirdLocale()
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val palette = LocalDialbirdColors.current
    val effectiveNowSec = if (nowSecState != null || nowSec != Long.MIN_VALUE) {
        nowSec
    } else {
        remember { System.currentTimeMillis() / 1000L }
    }
    val programPair by remember(programs, nowSecState, effectiveNowSec, replayList) {
        derivedStateOf {
            // ReplayGuideFilterPolicy already sorted eligible events by ascending start.
            if (replayList) programs.lastOrNull() to null
            else EpgSelectionPolicy.selectCurrentAndNext(programs, nowSecState?.value ?: effectiveNowSec)
        }
    }
    val (nowProg, nextProg) = programPair
    val timeRangeLabel = remember(nowProg?.startEpochSec, nowProg?.endEpochSec, activeTimeZone, use24Hour, activeLocale, isRtl) {
        if (nowProg != null && nowProg.endEpochSec > nowProg.startEpochSec) {
            LocaleFormatters.bidiWrap(
                "${formatEpochClock(nowProg.startEpochSec, activeTimeZone, use24Hour, activeLocale)} – ${formatEpochClock(nowProg.endEpochSec, activeTimeZone, use24Hour, activeLocale)}",
                isRtl,
            )
        } else {
            ""
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val currentOnPointerEnter by rememberUpdatedState(onPointerEnter)
        val currentOnPointerExit by rememberUpdatedState(onPointerExit)
        val hasPointerEnter = onPointerEnter != null || onPointerExit != null
        val cardMod = Modifier.weight(1f)
            .let {
                if (cardFocusRequester != null) it.focusRequester(cardFocusRequester) else it
            }
            .let {
                if (!isTv && hasPointerEnter) {
                    it.pointerInput(hasPointerEnter) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                when (ev.type) {
                                    PointerEventType.Enter -> currentOnPointerEnter?.invoke()
                                    PointerEventType.Exit -> currentOnPointerExit?.invoke()
                                    else -> Unit
                                }
                            }
                        }
                    }
                } else {
                    it
                }
            }
        val previewRail = Modifier
            .fillMaxWidth()
            .drawBehind {
                if (isPreviewing) {
                    val rw = 3.dp.toPx()
                    val rx = if (isRtl) size.width - rw else 0f
                    drawRect(palette.liveGreen, Offset(rx, 0f), Size(rw, size.height))
                }
            }
        val resolvedLabels = labels ?: rememberChannelGuideRowLabels()
        val nowTitle = nowProg?.title?.takeIf { it.isNotBlank() } ?: resolvedLabels.noScheduleInfo
        val nowTitleColor = if (nowProg != null) DialbirdWhite else DialbirdTextMuted
        val timedProg = nowProg?.takeIf { !replayList && it.endEpochSec > it.startEpochSec }
        val nextLabel = if (replayList) timeRangeLabel else nextProg?.let {
            stringResource(Res.string.guide_next_program, formatEpochClock(it.startEpochSec, activeTimeZone, use24Hour, activeLocale), it.title)
        }
        val channelOptionsLabel = resolvedLabels.channelOptions
        DialbirdDoubleRingCard(
            modifier = cardMod.guideChannelState(isFavorite, isPreviewing),
            onFocused = onFocused,
            onLongClick = onLongClick,
            longClickLabel = channelOptionsLabel,
            onClick = onClick,
        ) {
            if (isPhoneCompact) {
                Column(
                    modifier = previewRail.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ChannelBadgeOrLogo(channel = channel, size = 36.dp)
                        ChannelIdentity(
                            channel = channel,
                            isPreviewing = isPreviewing,
                            isFavorite = isFavorite,
                            isNowPlaying = isNowPlaying,
                            verifiedBadge = verifiedBadge,
                            isUnhealthy = isUnhealthy,
                            labels = resolvedLabels,
                            titleWeight = FontWeight.Bold,
                            starSize = 13.dp,
                            badgeSpacing = 5.dp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        text = nowTitle,
                        color = nowTitleColor,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (timedProg != null) {
                        ProgramProgress(
                            program = timedProg,
                            timeRangeLabel = timeRangeLabel,
                            nowSecState = nowSecState,
                            fallbackNowSec = effectiveNowSec,
                            isRtl = isRtl,
                            spacing = 8.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (nextLabel != null) {
                        Text(
                            text = nextLabel,
                            color = DialbirdTextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Row(
                    modifier = previewRail.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ChannelBadgeOrLogo(channel = channel, size = 44.dp)
                    Spacer(modifier = Modifier.width(14.dp))
                    ChannelIdentity(
                        channel = channel,
                        isPreviewing = isPreviewing,
                        isFavorite = isFavorite,
                        isNowPlaying = isNowPlaying,
                        verifiedBadge = verifiedBadge,
                        isUnhealthy = isUnhealthy,
                        labels = resolvedLabels,
                        titleWeight = FontWeight.SemiBold,
                        starSize = 14.dp,
                        badgeSpacing = 6.dp,
                        modifier = Modifier.weight(0.36f).widthIn(max = 270.dp),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Spacer(modifier = Modifier.width(1.dp).height(36.dp).background(DialbirdCardDivider.copy(alpha = 0.65f)))
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(0.64f)) {
                        Text(
                            text = nowTitle,
                            color = nowTitleColor,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (timedProg != null) {
                            Spacer(modifier = Modifier.height(5.dp))
                            ProgramProgress(
                                program = timedProg,
                                timeRangeLabel = timeRangeLabel,
                                nowSecState = nowSecState,
                                fallbackNowSec = effectiveNowSec,
                                isRtl = isRtl,
                                spacing = 10.dp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        if (nextLabel != null) {
                            Text(
                                text = nextLabel,
                                color = DialbirdTextMuted,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        val channelOptionsDesc = if ((isPhoneCompact || showOptions) && onLongClick != null) {
            stringResource(Res.string.a11y_channel_options_for, channel.title)
        } else {
            ""
        }
        if (isPhoneCompact && onLongClick != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onToggleFavorite != null) DialbirdFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
                DialbirdActionPill("⋮", maxLines = 1, contentDescription = channelOptionsDesc, onClick = onLongClick)
            }
        } else {
            if (showOptions && onLongClick != null) {
                DialbirdActionPill("⋮", maxLines = 1, contentDescription = channelOptionsDesc, onClick = onLongClick)
            }
            if (onToggleFavorite != null) DialbirdFavoritePill(isFavorite = isFavorite, onClick = onToggleFavorite)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChannelIdentity(
    channel: ChannelEntity,
    isPreviewing: Boolean,
    isFavorite: Boolean,
    isNowPlaying: Boolean,
    verifiedBadge: String?,
    isUnhealthy: Boolean,
    labels: ChannelGuideRowLabels,
    titleWeight: FontWeight,
    starSize: Dp,
    badgeSpacing: Dp,
    modifier: Modifier,
) {
    Column(modifier = modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            channel.channelNumber?.let { num ->
                Text(
                    text = num.toString(),
                    color = if (isPreviewing) DialbirdAccentText else DialbirdTextMuted,
                    style = TabularTextStyle,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            Text(
                text = channel.title,
                color = if (isPreviewing) DialbirdAccentText else DialbirdWhite,
                fontSize = 14.sp,
                fontWeight = titleWeight,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (isFavorite) {
                DialbirdFavoriteStarGlyph(filled = true, tint = DialbirdAccentText, size = starSize)
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(badgeSpacing),
            verticalArrangement = Arrangement.spacedBy(3.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (isPreviewing) {
                Box(Modifier.width(6.dp).height(6.dp).clip(CircleShape).background(DialbirdLiveGreen))
            }
            Text(DialbirdStringMappers.localizedBucketLabel(channel.bucket), color = DialbirdTextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (isNowPlaying) DialbirdMetadataTag(labels.nowPlayingBadge, DialbirdLiveGreen)
            if (verifiedBadge != null) DialbirdMetadataTag(verifiedBadge, DialbirdLiveGreen)
            else if (channel.heightPx > 0) {
                val hint = remember(channel.heightPx, channel.title, channel.tvgName) {
                    ChannelDirectoryPolicy.formatChannelHint(channel.heightPx, channel.title, channel.tvgName)
                }
                DialbirdMetadataTag(hint, DialbirdAccentText)
            }
            if (channel.hasCatchup) DialbirdMetadataTag(labels.catchupBadge, DialbirdLiveGreen)
            if (isUnhealthy) DialbirdMetadataTag(labels.offlineBadge, DialbirdRose)
        }
    }
}

/** Reads [nowSecState] only while drawing, so a clock tick redraws the bar without recomposing the row. */
@Composable
private fun ProgramProgress(
    program: EpgProgramEntity,
    timeRangeLabel: String,
    nowSecState: State<Long>?,
    fallbackNowSec: Long,
    isRtl: Boolean,
    spacing: Dp,
    modifier: Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        val trackColor = LocalDialbirdColors.current.cardDivider
        val fillColor = LocalDialbirdColors.current.accentText
        Spacer(
            modifier = Modifier
                .weight(1f)
                .height(3.dp)
                .drawBehind {
                    val cur = nowSecState?.value ?: fallbackNowSec
                    val dur = (program.endEpochSec - program.startEpochSec).coerceAtLeast(1L).toFloat()
                    val frac = ((cur - program.startEpochSec).toFloat() / dur).coerceIn(0f, 1f)
                    val r = CornerRadius(size.height / 2f)
                    drawRoundRect(trackColor, cornerRadius = r)
                    val fw = size.width * frac
                    if (fw > 0f) {
                        val left = if (isRtl) size.width - fw else 0f
                        drawRoundRect(fillColor, Offset(left, 0f), Size(fw, size.height), r)
                    }
                },
        )
        if (timeRangeLabel.isNotEmpty()) {
            Text(
                text = timeRangeLabel,
                color = DialbirdTextSubtle,
                style = TabularTextStyle,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun restoreChannelOrFallbackFocus(
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
): Boolean {
    val restored = runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
    if (restored) return true
    return runCatching { fallbackFocusRequester.requestFocus() }.getOrDefault(false)
}

@Composable
fun RestoreChannelFocusEffect(
    pendingRestore: Boolean,
    focusSeq: Int,
    targetChannelId: String?,
    listItemIndex: Int,
    scrollToItem: suspend (Int) -> Unit,
    targetFocusRequester: FocusRequester,
    fallbackFocusRequester: FocusRequester,
    onConsumed: () -> Unit,
    deferRestore: Boolean = false,
) {
    val currentListItemIndex by rememberUpdatedState(listItemIndex)
    val currentScrollToItem by rememberUpdatedState(scrollToItem)
    val currentOnConsumed by rememberUpdatedState(onConsumed)
    LaunchedEffect(pendingRestore, focusSeq, targetChannelId, deferRestore) {
        if (!pendingRestore || focusSeq <= 0 || deferRestore) return@LaunchedEffect
        delay(24L)
        val idx = currentListItemIndex
        val resolved = if (idx >= 0) {
            currentScrollToItem(idx)
            delay(24L)
            val firstTry = runCatching { targetFocusRequester.requestFocus() }.getOrDefault(false)
            if (firstTry) {
                true
            } else {
                delay(24L)
                restoreChannelOrFallbackFocus(targetFocusRequester, fallbackFocusRequester)
            }
        } else {
            runCatching { fallbackFocusRequester.requestFocus() }.getOrDefault(false) || true
        }
        if (resolved) {
            currentOnConsumed()
        }
    }
}
